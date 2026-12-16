#!/usr/bin/env python3
"""Bookfriend 告警端到端演练校验器（由 scripts/alert-drill.sh 调用）。

流程：
1. 向演练桩注入指标（POST /inject），使 monitoring/alerts.yml 中的真实规则进入 firing；
2. 等待 Alertmanager 通过 webhook 把 firing payload 推到演练桩，校验 payload 字段；
3. 确认 Prometheus / Alertmanager API 中告警为 firing；
4. 注入恢复值，等待 resolved webhook，校验 endsAt 等字段；
5. 确认 Prometheus / Alertmanager 中告警已恢复；
6. 计算并记录通知延迟（告警 startsAt/endsAt → webhook 接收时间），写出证据 JSON。

仅使用 Python 标准库；不依赖第三方包。退出码：0=全部通过，1=失败，2=参数错误。
"""

from __future__ import annotations

import argparse
import json
import math
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone

# 演练用例：告警名、期望严重级别、注入指标、注入标签、触发值、恢复值、规则 for 提示。
# 触发/恢复值按真实规则语义选择（多数指标 > 0 触发；BackupFailed 是 == 0 触发，恢复写 1）。
CASES = [
    {
        "alert": "PaymentCallbackInboxDead",
        "severity": "critical",
        "metric": "bookfriend_payment_callback_inbox_dead",
        "labels": {},
        "fire": "1",
        "resolve": "0",
        "for": "1m",
        "default": True,
        "purpose": "回调 Inbox DEAD",
    },
    {
        "alert": "MockPayReconMismatch",
        "severity": "critical",
        "metric": "mockpay_recon_mismatch",
        "labels": {},
        "fire": "2",
        "resolve": "0",
        "for": "1m",
        "default": True,
        "purpose": "mockpay 渠道对账 mismatch",
    },
    {
        "alert": "RedisCircuitOpen",
        "severity": "warning",
        "metric": "redis_resilience_state",
        "labels": {"component": "pricing"},
        "fire": "1",
        "resolve": "0",
        "for": "1m",
        "default": True,
        "purpose": "Redis 熔断打开",
    },
    {
        "alert": "RefundUnknownAged",
        "severity": "critical",
        "metric": "bookfriend_refund_unknown_aged",
        "labels": {},
        "fire": "1",
        "resolve": "0",
        "for": "2m",
        "default": True,
        "purpose": "退款 UNKNOWN 持续",
    },
    {
        "alert": "BackupFailed",
        "severity": "critical",
        "metric": "bookfriend_backup_last_status",
        "labels": {},
        "fire": "0",
        "resolve": "1",
        "for": "2m",
        "default": True,
        "purpose": "备份任务失败",
    },
    {
        "alert": "QuotaExpiredUnreported",
        "severity": "warning",
        "metric": "bookfriend_quota_unreported_expired",
        "labels": {},
        "fire": "1",
        "resolve": "0",
        "for": "5m",
        "default": True,
        "purpose": "过期/释放预留在 10m 内未上报",
    },
    {
        "alert": "QuotaUnbilledUsers",
        "severity": "warning",
        "metric": "quota_unbilled_users",
        "labels": {},
        "fire": "1",
        "resolve": "0",
        "for": "5m",
        "default": True,
        "purpose": "未结清 unbilled 用户数",
    },
    {
        "alert": "BackupStale",
        "severity": "critical",
        "metric": "bookfriend_backup_last_success_timestamp_seconds",
        "labels": {},
        "fire": "0",
        "resolve": "@now",
        "for": "10m",
        "default": False,
        "purpose": "备份成功时间过期/从未成功（慢用例，默认不跑）",
    },
    {
        "alert": "QuotaUnbilledAged",
        "severity": "warning",
        "metric": "quota_unbilled_oldest_age",
        "labels": {},
        "fire": "90000",
        "resolve": "0",
        "for": "10m",
        "default": False,
        "purpose": "未结清账龄 > 24h（慢用例，默认不跑）",
    },
]

CASES_BY_ALERT = {case["alert"]: case for case in CASES}
ALL_ALERTS = [case["alert"] for case in CASES]
DEFAULT_ALERTS = [case["alert"] for case in CASES if case["default"]]


class DrillError(RuntimeError):
    pass


def utc_iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3] + "Z"


def parse_iso(ts: str | None) -> float | None:
    if not ts:
        return None
    value = ts.strip()
    if value.endswith("Z"):
        value = value[:-1] + "+00:00"
    try:
        return datetime.fromisoformat(value).timestamp()
    except ValueError:
        return None


def is_unset_end(ts: str | None) -> bool:
    parsed = parse_iso(ts)
    return parsed is None or parsed < 0 or datetime.fromtimestamp(parsed, tz=timezone.utc).year < 2000


def http_request(method: str, url: str, payload: dict | None = None, timeout: float = 10.0) -> bytes:
    body = None
    headers = {"Accept": "application/json"}
    if payload is not None:
        body = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    request = urllib.request.Request(url, data=body, method=method, headers=headers)
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read()


def http_json(method: str, url: str, payload: dict | None = None, timeout: float = 10.0):
    raw = http_request(method, url, payload, timeout)
    return json.loads(raw.decode("utf-8"))


def wait_http_ok(url: str, timeout: float, label: str) -> None:
    deadline = time.time() + timeout
    last_error = None
    while time.time() < deadline:
        try:
            http_request("GET", url, timeout=3.0)
            return
        except Exception as error:  # noqa: BLE001 - 轮询就绪
            last_error = error
        time.sleep(1)
    raise DrillError(f"{label} not ready at {url} within {timeout:.0f}s: {last_error}")


def prom_query_scalar(prom_url: str, query: str) -> list[tuple[dict, float]]:
    encoded = urllib.parse.urlencode({"query": query})
    payload = http_json("GET", f"{prom_url}/api/v1/query?{encoded}")
    if payload.get("status") != "success":
        raise DrillError(f"prometheus query failed: {payload.get('error')}")
    result = []
    for item in (payload.get("data") or {}).get("result") or []:
        result.append((item.get("metric") or {}, float(item["value"][1])))
    return result


def prom_active_alerts(prom_url: str) -> list[dict]:
    payload = http_json("GET", f"{prom_url}/api/v1/alerts")
    if payload.get("status") != "success":
        raise DrillError(f"prometheus alerts query failed: {payload.get('error')}")
    return (payload.get("data") or {}).get("alerts") or []


def prom_alert_by_name(alerts: list[dict], alertname: str) -> dict | None:
    for alert in alerts:
        if (alert.get("labels") or {}).get("alertname") == alertname:
            return alert
    return None


def am_active_alerts(am_url: str) -> list[dict]:
    query = urllib.parse.urlencode({"active": "true", "silenced": "false", "inhibited": "false"})
    payload = http_json("GET", f"{am_url}/api/v2/alerts?{query}")
    return payload if isinstance(payload, list) else []


def am_alert_by_name(alerts: list[dict], alertname: str) -> dict | None:
    for alert in alerts:
        if (alert.get("labels") or {}).get("alertname") == alertname:
            return alert
    return None


def stop_alert_in_events(events: list[dict], alertname: str, expected_status: str):
    for event in events:
        if event.get("status") != expected_status:
            continue
        for alert in event.get("alerts") or []:
            labels = alert.get("labels") or {}
            if labels.get("alertname") == alertname and alert.get("status") == expected_status:
                return event, alert
    return None


def fetch_events(stub_url: str) -> list[dict]:
    state = http_json("GET", f"{stub_url}/events")
    return state.get("webhook_events") or []


def resolve_cases(spec: str) -> list[dict]:
    spec = (spec or "default").strip()
    if spec == "default":
        names = DEFAULT_ALERTS
    elif spec == "all":
        names = ALL_ALERTS
    else:
        names = [name.strip() for name in spec.split(",") if name.strip()]
        if not names:
            raise DrillError("--alerts must be 'default', 'all' or a comma-separated alert list")
        unknown = [name for name in names if name not in CASES_BY_ALERT]
        if unknown:
            raise DrillError(
                f"unknown alert(s): {', '.join(unknown)}; valid: {', '.join(ALL_ALERTS)}"
            )
        deduped = []
        for name in names:
            if name not in deduped:
                deduped.append(name)
        names = deduped
    return [dict(CASES_BY_ALERT[name]) for name in names]


def write_evidence(path: str, evidence: dict) -> None:
    directory = os.path.dirname(os.path.abspath(path))
    if directory:
        os.makedirs(directory, exist_ok=True)
    tmp = f"{path}.tmp.{os.getpid()}"
    with open(tmp, "w", encoding="utf-8") as handle:
        json.dump(evidence, handle, ensure_ascii=False, indent=2)
        handle.write("\n")
    os.replace(tmp, path)


def run(args: argparse.Namespace) -> int:
    cases = resolve_cases(args.alerts)
    for case in cases:
        case["injected"] = {}
        case["webhook"] = {}
        case["latency_seconds"] = {}
        case["payload_checks"] = {}
    evidence: dict = {
        "tool": "scripts/alert-drill-check.py",
        "mode": args.mode,
        "label": args.label,
        "started_at": time.time(),
        "started_at_iso": utc_iso(time.time()),
        "prometheus_url": args.prom_url,
        "alertmanager_url": args.am_url,
        "stub_url": args.stub_url,
        "alerts": [case["alert"] for case in cases],
        "cases": cases,
        "checks": [],
        "errors": [],
        "webhook_events": [],
    }
    checks = evidence["checks"]

    def record(name: str, ok: bool, detail: str = "") -> bool:
        checks.append({"name": name, "ok": bool(ok), "detail": detail})
        if not ok:
            evidence["errors"].append(f"{name}: {detail}" if detail else name)
        return bool(ok)

    exit_code = 1
    try:
        wait_http_ok(f"{args.prom_url}/-/ready", 90, "prometheus")
        wait_http_ok(f"{args.am_url}/-/ready", 90, "alertmanager")
        wait_http_ok(f"{args.stub_url}/healthz", 90, "alert-sink")
        record("services_ready", True, "prometheus/alertmanager/alert-sink ready")

        deadline = time.time() + 60
        target_up = False
        while time.time() < deadline:
            series = prom_query_scalar(args.prom_url, 'up{job="alert-drill"}')
            if series and all(value == 1.0 for _, value in series):
                target_up = True
                break
            time.sleep(1)
        if not record("prometheus_target_up", target_up, 'up{job="alert-drill"} == 1'):
            raise DrillError("prometheus is not scraping the drill target")

        http_json("POST", f"{args.stub_url}/reset", {})
        record("stub_reset", True, "cleared previous drill state")

        for case in cases:
            response = http_json(
                "POST",
                f"{args.stub_url}/inject",
                {"metric": case["metric"], "labels": case["labels"], "value": case["fire"]},
            )
            case["injected"]["fire_at"] = float(response.get("injected_at", time.time()))
            case["injected"]["fire_iso"] = response.get("injected_at_iso")
            case["injected"]["fire_series"] = response.get("series")
            case["injected"]["fire_value"] = case["fire"]
        record(
            "metrics_injected_firing",
            True,
            "; ".join(f"{case['metric']}={case['fire']}" for case in cases),
        )

        # ---- 等待 firing webhook ----
        fire_deadline = time.time() + args.fire_timeout
        firing_found: dict[str, tuple[dict, dict]] = {}
        last_events: list[dict] = []
        last_poll_error = None
        while time.time() < fire_deadline and len(firing_found) < len(cases):
            try:
                last_events = fetch_events(args.stub_url)
                for case in cases:
                    if case["alert"] in firing_found:
                        continue
                    hit = stop_alert_in_events(last_events, case["alert"], "firing")
                    if hit:
                        firing_found[case["alert"]] = hit
            except Exception as error:  # noqa: BLE001 - 轮询容错
                last_poll_error = error
            if len(firing_found) < len(cases):
                time.sleep(args.poll_interval)
        evidence["webhook_events_at_firing"] = last_events
        missing_firing = [case["alert"] for case in cases if case["alert"] not in firing_found]
        if not record(
            "firing_webhooks_received",
            not missing_firing,
            f"received={len(firing_found)}/{len(cases)}"
            + (f" missing={missing_firing}" if missing_firing else "")
            + (f" last_poll_error={last_poll_error}" if last_poll_error else ""),
        ):
            raise DrillError(
                f"timed out after {args.fire_timeout:.0f}s waiting for firing webhooks: {missing_firing}"
            )
        for case in cases:
            event, alert = firing_found[case["alert"]]
            case["webhook"]["firing_event"] = event
            case["webhook"]["firing_alert"] = alert
            case["webhook"]["firing_received_at"] = float(event["received_at"])

        # ---- 校验 firing payload 字段 ----
        payload_failures = []
        for case in cases:
            alert = case["webhook"]["firing_alert"]
            event = case["webhook"]["firing_event"]
            labels = alert.get("labels") or {}
            annotations = alert.get("annotations") or {}
            starts_at = parse_iso(alert.get("startsAt"))
            checks_detail = {
                "receiver": event.get("receiver"),
                "event_status": event.get("status"),
                "alert_status": alert.get("status"),
                "labels": labels,
                "annotations": annotations,
                "startsAt": alert.get("startsAt"),
                "endsAt": alert.get("endsAt"),
                "generatorURL": alert.get("generatorURL"),
                "fingerprint": alert.get("fingerprint"),
                "groupLabels": event.get("groupLabels"),
                "payload_version": event.get("version"),
            }
            problems = []
            if event.get("receiver") != "bookfriend-webhook":
                problems.append(f"receiver={event.get('receiver')!r}")
            if event.get("status") != "firing":
                problems.append(f"event.status={event.get('status')!r}")
            if alert.get("status") != "firing":
                problems.append(f"alert.status={alert.get('status')!r}")
            if labels.get("alertname") != case["alert"]:
                problems.append(f"alertname={labels.get('alertname')!r}")
            if labels.get("severity") != case["severity"]:
                problems.append(f"severity={labels.get('severity')!r}")
            for key, value in case["labels"].items():
                if labels.get(key) != value:
                    problems.append(f"label {key}={labels.get(key)!r}")
            if (event.get("groupLabels") or {}).get("alertname") != case["alert"]:
                problems.append(f"groupLabels.alertname={event.get('groupLabels')!r}")
            if not annotations.get("summary"):
                problems.append("annotations.summary is empty")
            if starts_at is None:
                problems.append(f"startsAt invalid: {alert.get('startsAt')!r}")
            if not is_unset_end(alert.get("endsAt")):
                problems.append(f"firing endsAt should be unset, got {alert.get('endsAt')!r}")
            generator_url = alert.get("generatorURL") or ""
            if "/graph" not in generator_url:
                problems.append(f"generatorURL missing /graph: {generator_url!r}")
            if not alert.get("fingerprint"):
                problems.append("fingerprint is empty")
            checks_detail["problems"] = problems
            case["payload_checks"]["firing"] = checks_detail
            if problems:
                payload_failures.append(f"{case['alert']}: {'; '.join(problems)}")
        record(
            "firing_payload_valid",
            not payload_failures,
            "all payload fields verified" if not payload_failures else " | ".join(payload_failures),
        )

        # ---- Prometheus / Alertmanager 状态确认 ----
        prom_firing = {}
        am_firing = {}
        deadline = time.time() + 45
        while time.time() < deadline:
            prom_alerts = prom_active_alerts(args.prom_url)
            am_alerts = am_active_alerts(args.am_url)
            for case in cases:
                name = case["alert"]
                if name not in prom_firing:
                    alert = prom_alert_by_name(prom_alerts, name)
                    if alert and alert.get("state") == "firing":
                        prom_firing[name] = alert
                if name not in am_firing:
                    alert = am_alert_by_name(am_alerts, name)
                    if alert and (alert.get("status") or {}).get("state") == "active":
                        am_firing[name] = alert
            if len(prom_firing) == len(cases) and len(am_firing) == len(cases):
                break
            time.sleep(2)
        record(
            "prometheus_firing_state",
            len(prom_firing) == len(cases),
            f"{len(prom_firing)}/{len(cases)} alerts firing in Prometheus /api/v1/alerts",
        )
        record(
            "alertmanager_active_state",
            len(am_firing) == len(cases),
            f"{len(am_firing)}/{len(cases)} alerts active in Alertmanager /api/v2/alerts",
        )

        # ---- 恢复 ----
        for case in cases:
            resolve_value = case["resolve"]
            if resolve_value == "@now":
                resolve_value = str(int(time.time()))
            response = http_json(
                "POST",
                f"{args.stub_url}/inject",
                {"metric": case["metric"], "labels": case["labels"], "value": resolve_value},
            )
            case["injected"]["resolve_at"] = float(response.get("injected_at", time.time()))
            case["injected"]["resolve_iso"] = response.get("injected_at_iso")
            case["injected"]["resolve_series"] = response.get("series")
            case["injected"]["resolve_value"] = resolve_value
        record(
            "metrics_injected_resolved",
            True,
            "; ".join(f"{case['metric']}={case['injected']['resolve_value']}" for case in cases),
        )

        # ---- 等待 resolved webhook ----
        resolve_deadline = time.time() + args.resolve_timeout
        resolved_found: dict[str, tuple[dict, dict]] = {}
        last_events = []
        last_poll_error = None
        while time.time() < resolve_deadline and len(resolved_found) < len(cases):
            try:
                last_events = fetch_events(args.stub_url)
                for case in cases:
                    if case["alert"] in resolved_found:
                        continue
                    hit = stop_alert_in_events(last_events, case["alert"], "resolved")
                    if hit:
                        resolved_found[case["alert"]] = hit
            except Exception as error:  # noqa: BLE001 - 轮询容错
                last_poll_error = error
            if len(resolved_found) < len(cases):
                time.sleep(args.poll_interval)
        evidence["webhook_events"] = last_events
        missing_resolved = [case["alert"] for case in cases if case["alert"] not in resolved_found]
        if not record(
            "resolved_webhooks_received",
            not missing_resolved,
            f"received={len(resolved_found)}/{len(cases)}"
            + (f" missing={missing_resolved}" if missing_resolved else "")
            + (f" last_poll_error={last_poll_error}" if last_poll_error else ""),
        ):
            raise DrillError(
                f"timed out after {args.resolve_timeout:.0f}s waiting for resolved webhooks: {missing_resolved}"
            )
        for case in cases:
            event, alert = resolved_found[case["alert"]]
            case["webhook"]["resolved_event"] = event
            case["webhook"]["resolved_alert"] = alert
            case["webhook"]["resolved_received_at"] = float(event["received_at"])

        # ---- 校验 resolved payload 字段 ----
        resolved_failures = []
        for case in cases:
            alert = case["webhook"]["resolved_alert"]
            event = case["webhook"]["resolved_event"]
            labels = alert.get("labels") or {}
            problems = []
            if event.get("receiver") != "bookfriend-webhook":
                problems.append(f"receiver={event.get('receiver')!r}")
            if event.get("status") != "resolved":
                problems.append(f"event.status={event.get('status')!r}")
            if alert.get("status") != "resolved":
                problems.append(f"alert.status={alert.get('status')!r}")
            if labels.get("alertname") != case["alert"]:
                problems.append(f"alertname={labels.get('alertname')!r}")
            if labels.get("severity") != case["severity"]:
                problems.append(f"severity={labels.get('severity')!r}")
            if is_unset_end(alert.get("endsAt")):
                problems.append(f"endsAt not set: {alert.get('endsAt')!r}")
            if (event.get("groupLabels") or {}).get("alertname") != case["alert"]:
                problems.append(f"groupLabels.alertname={event.get('groupLabels')!r}")
            case["payload_checks"]["resolved"] = {
                "receiver": event.get("receiver"),
                "event_status": event.get("status"),
                "alert_status": alert.get("status"),
                "labels": labels,
                "endsAt": alert.get("endsAt"),
                "problems": problems,
            }
            if problems:
                resolved_failures.append(f"{case['alert']}: {'; '.join(problems)}")
        record(
            "resolved_payload_valid",
            not resolved_failures,
            "all resolved payload fields verified" if not resolved_failures else " | ".join(resolved_failures),
        )

        # ---- 恢复后的 Prometheus / Alertmanager 状态 ----
        remaining_prom: list[str] = []
        remaining_am: list[str] = []
        deadline = time.time() + 60
        while time.time() < deadline:
            prom_alerts = prom_active_alerts(args.prom_url)
            am_alerts = am_active_alerts(args.am_url)
            remaining_prom = [c["alert"] for c in cases if prom_alert_by_name(prom_alerts, c["alert"])]
            remaining_am = [c["alert"] for c in cases if am_alert_by_name(am_alerts, c["alert"])]
            if not remaining_prom and not remaining_am:
                break
            time.sleep(2)
        record(
            "prometheus_resolved_state",
            not remaining_prom,
            "all drill alerts cleared from Prometheus" if not remaining_prom else f"still present: {remaining_prom}",
        )
        record(
            "alertmanager_resolved_state",
            not remaining_am,
            "all drill alerts inactive in Alertmanager" if not remaining_am else f"still active: {remaining_am}",
        )

        # ---- 延迟统计 ----
        latencies = []
        for case in cases:
            firing_alert = case["webhook"]["firing_alert"]
            resolved_alert = case["webhook"]["resolved_alert"]
            fire_received = case["webhook"]["firing_received_at"]
            resolve_received = case["webhook"]["resolved_received_at"]
            starts_at = parse_iso(firing_alert.get("startsAt"))
            ends_at = parse_iso(resolved_alert.get("endsAt"))
            inject_fire = case["injected"]["fire_at"]
            inject_resolve = case["injected"]["resolve_at"]
            latency = {
                "alert": case["alert"],
                "for_rule": case["for"],
                "inject_to_alert_start_seconds": round(starts_at - inject_fire, 3) if starts_at else None,
                "inject_to_firing_webhook_seconds": round(fire_received - inject_fire, 3),
                "notification_delay_seconds": round(fire_received - starts_at, 3) if starts_at else None,
                "inject_resolve_to_resolved_webhook_seconds": round(resolve_received - inject_resolve, 3),
                "resolved_notification_delay_seconds": round(resolve_received - ends_at, 3) if ends_at else None,
                "firing_webhook_to_resolved_webhook_seconds": round(resolve_received - fire_received, 3),
                "startsAt": firing_alert.get("startsAt"),
                "endsAt": resolved_alert.get("endsAt"),
                "firing_received_at_iso": utc_iso(fire_received),
                "resolved_received_at_iso": utc_iso(resolve_received),
            }
            case["latency_seconds"] = latency
            latencies.append(latency)
        evidence["latencies"] = latencies
        notify_delays = [item["notification_delay_seconds"] for item in latencies
                         if item["notification_delay_seconds"] is not None]
        resolved_delays = [item["resolved_notification_delay_seconds"] for item in latencies
                           if item["resolved_notification_delay_seconds"] is not None]
        evidence["latency_summary"] = {
            "notification_delay_seconds": {
                "count": len(notify_delays),
                "min": min(notify_delays) if notify_delays else None,
                "max": max(notify_delays) if notify_delays else None,
                "avg": round(sum(notify_delays) / len(notify_delays), 3) if notify_delays else None,
            },
            "resolved_notification_delay_seconds": {
                "count": len(resolved_delays),
                "min": min(resolved_delays) if resolved_delays else None,
                "max": max(resolved_delays) if resolved_delays else None,
                "avg": round(sum(resolved_delays) / len(resolved_delays), 3) if resolved_delays else None,
            },
        }
        delay_sane = all(delay is not None and delay >= -5 for delay in notify_delays + resolved_delays)
        record(
            "notification_latency_recorded",
            delay_sane and len(notify_delays) == len(cases) and len(resolved_delays) == len(cases),
            json.dumps(evidence["latency_summary"], ensure_ascii=False),
        )
        exit_code = 0 if not evidence["errors"] else 1
    except Exception as error:  # noqa: BLE001 - 统一产出证据
        evidence["errors"].append(f"{type(error).__name__}: {error}")
        if not evidence.get("webhook_events"):
            try:
                evidence["webhook_events"] = fetch_events(args.stub_url)
            except Exception:  # noqa: BLE001 - 证据收集失败不覆盖原始错误
                pass
        exit_code = 1
    finally:
        evidence["passed"] = exit_code == 0
        evidence["finished_at"] = time.time()
        evidence["finished_at_iso"] = utc_iso(evidence["finished_at"])
        evidence["duration_seconds"] = round(evidence["finished_at"] - evidence["started_at"], 3)
        evidence["evidence_path"] = os.path.abspath(args.evidence)
        write_evidence(args.evidence, evidence)

    print_summary(evidence)
    return exit_code


def print_summary(evidence: dict) -> None:
    print("")
    print("=== Bookfriend 告警端到端演练结果 ===")
    print(f"mode={evidence['mode']} label={evidence.get('label')} passed={evidence['passed']} "
          f"duration={evidence['duration_seconds']}s")
    print(f"alerts={', '.join(evidence['alerts'])}")
    for check in evidence["checks"]:
        status = "PASS" if check["ok"] else "FAIL"
        detail = f" -- {check['detail']}" if check.get("detail") else ""
        print(f"[{status}] {check['name']}{detail}")
    latencies = evidence.get("latencies") or []
    if latencies:
        print("")
        print("告警 -> webhook 通知延迟（秒）：")
        print(f"{'alert':<30} {'for':>4} {'start->webhook':>15} {'inject->webhook':>16} "
              f"{'end->resolved':>14} {'inject->resolved':>17}")
        for item in latencies:
            def fmt(value):
                return "-" if value is None else f"{value:.3f}"
            print(f"{item['alert']:<30} {item['for_rule']:>4} "
                  f"{fmt(item['notification_delay_seconds']):>15} "
                  f"{fmt(item['inject_to_firing_webhook_seconds']):>16} "
                  f"{fmt(item['resolved_notification_delay_seconds']):>14} "
                  f"{fmt(item['inject_resolve_to_resolved_webhook_seconds']):>17}")
    if evidence.get("errors"):
        print("")
        print("失败/错误：")
        for error in evidence["errors"]:
            print(f"  - {error}")
    print("")
    print(f"evidence={evidence.get('evidence_path', '')}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Bookfriend alert end-to-end drill verifier")
    parser.add_argument("--mode", default="compose", choices=["compose", "local"])
    parser.add_argument("--label", default="")
    parser.add_argument("--prom-url", required=True)
    parser.add_argument("--am-url", required=True)
    parser.add_argument("--stub-url", required=True)
    parser.add_argument("--alerts", default="default",
                        help="default | all | comma-separated alert names")
    parser.add_argument("--fire-timeout", type=float, default=480.0)
    parser.add_argument("--resolve-timeout", type=float, default=300.0)
    parser.add_argument("--poll-interval", type=float, default=2.0)
    parser.add_argument("--evidence", required=True)
    args = parser.parse_args()
    if not math.isfinite(args.fire_timeout) or args.fire_timeout <= 0:
        print("ERROR: --fire-timeout must be > 0", file=sys.stderr)
        return 2
    if not math.isfinite(args.resolve_timeout) or args.resolve_timeout <= 0:
        print("ERROR: --resolve-timeout must be > 0", file=sys.stderr)
        return 2
    if args.poll_interval <= 0:
        print("ERROR: --poll-interval must be > 0", file=sys.stderr)
        return 2
    try:
        resolve_cases(args.alerts)
    except DrillError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 2
    try:
        exit_code = run(args)
    except DrillError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("interrupted", file=sys.stderr)
        return 130
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
