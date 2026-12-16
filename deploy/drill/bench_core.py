#!/usr/bin/env python3
"""014B benchmark runner: closed-loop HTTP/Dubbo/LLM/SSE measurements and resource sampling.

Only public gateway endpoints, the management plane, Prometheus text output, the drill
center API and local container runtime files are read. Plaintext credentials are never
written to the result file or printed.
"""
from __future__ import annotations

import copy
import http.client
import json
import os
import platform
import re
import socket
import statistics
import subprocess
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

from drill_lib import (  # noqa: E402
    CENTER_URL,
    DEMO_A_URL,
    FAKE_FALLBACK_URL,
    FAKE_PRIMARY_URL,
    GATEWAY_URL,
    CenterClient,
    DrillError,
    container_id,
    center_wait_settled,
    docker,
    evidence_dir,
    gateway_metrics_text,
    gateway_ready,
    gateway_snapshot,
    http_json,
    llm_model,
    load_secrets,
    read_env_file,
    render_base_config,
    request,
    sha256_hex,
    truncate,
    wait_until,
    write_json,
)

CPU_COUNT = os.cpu_count() or 1
CLIENT_CPU_SATURATION_CORES = 0.90
SSE_LEVELS = (2, 8, 16)
SSE_EVENTS = 10
SSE_INTERVAL_MS = 100
LLM_BENCH_QUOTA = 1_000_000_000


def out(message: str) -> None:
    print(message, flush=True)


# ---------------------------------------------------------------------------
# metric / runtime sampling helpers


def metric_rows(text: str) -> List[Tuple[str, Dict[str, str], float]]:
    rows: List[Tuple[str, Dict[str, str], float]] = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        match = re.match(r"^([A-Za-z_:][A-Za-z0-9_:]*)(?:\{(.*)\})?\s+([-+0-9.eE]+)$", line)
        if not match:
            continue
        name, labels_text, value_text = match.groups()
        labels: Dict[str, str] = {}
        if labels_text:
            for key, value in re.findall(r'([A-Za-z_][A-Za-z0-9_]*)="((?:\\.|[^"])*)"', labels_text):
                labels[key] = value.replace('\\"', '"').replace("\\\\", "\\")
        try:
            rows.append((name, labels, float(value_text)))
        except ValueError:
            continue
    return rows


def metric_value(text: str, name: str, labels: Optional[Dict[str, str]] = None) -> float:
    labels = labels or {}
    total = 0.0
    for metric_name, metric_labels, value in metric_rows(text):
        if metric_name != name:
            continue
        if all(metric_labels.get(key) == expected for key, expected in labels.items()):
            total += value
    return total


def _add(target: Dict[str, float], key: str, value: float) -> None:
    target[key] = round(target.get(key, 0.0) + value, 6)


def gateway_metrics_snapshot() -> Dict[str, Any]:
    text = gateway_metrics_text()
    snap: Dict[str, Any] = {
        "httpRequests": 0.0,
        "httpByStatus": {},
        "httpByRoute": {},
        "httpByOutcome": {},
        "upstreamAttempts": 0.0,
        "upstreamAttemptsByResult": {},
        "retries": 0.0,
        "rateLimitByOutcome": {},
        "llmCompletedCount": 0.0,
        "llmCompletedByResult": {},
        "llmFirstByteCount": 0.0,
        "llmStreamDurationByResult": {},
        "llmTokensByKind": {},
        "llmCostMicrounits": 0.0,
        "llmQuotaByResult": {},
        "llmQuotaErrorsByReason": {},
        "llmFailoverByReason": {},
        "llmAccountingByResult": {},
        "llmStreamsActive": 0.0,
        "serviceInstances": {},
        "jvmHeapUsedBytes": 0.0,
        "jvmHeapMaxBytes": 0.0,
        "jvmNonHeapUsedBytes": 0.0,
        "jvmGcPauseCount": 0.0,
        "jvmGcPauseSeconds": 0.0,
        "jvmThreadsLive": 0.0,
        "jvmThreadsDaemon": 0.0,
        "processCpuUsage": 0.0,
        "systemCpuUsage": 0.0,
    }
    for name, labels, value in metric_rows(text):
        if name == "argusgate_http_requests_total":
            snap["httpRequests"] += value
            _add(snap["httpByStatus"], labels.get("status", "-"), value)
            _add(snap["httpByRoute"], labels.get("route", "-"), value)
            _add(snap["httpByOutcome"], labels.get("outcome", "-"), value)
        elif name == "argusgate_http_upstream_attempts_total":
            snap["upstreamAttempts"] += value
            _add(snap["upstreamAttemptsByResult"], labels.get("result", "-"), value)
        elif name == "argusgate_http_retries_total":
            snap["retries"] += value
        elif name == "argusgate_rate_limit_decisions_total":
            _add(snap["rateLimitByOutcome"], labels.get("outcome", "-"), value)
        elif name == "argusgate_llm_duration_seconds_count":
            snap["llmCompletedCount"] += value
            _add(snap["llmCompletedByResult"], labels.get("result", "-"), value)
        elif name == "argusgate_llm_first_byte_seconds_count":
            snap["llmFirstByteCount"] += value
        elif name == "argusgate_llm_stream_duration_seconds_count":
            _add(snap["llmStreamDurationByResult"], labels.get("result", "-"), value)
        elif name == "argusgate_llm_tokens_total":
            _add(snap["llmTokensByKind"], labels.get("kind", "-"), value)
        elif name == "argusgate_llm_cost_microunits_total":
            snap["llmCostMicrounits"] += value
        elif name == "argusgate_llm_quota_total":
            _add(snap["llmQuotaByResult"], labels.get("result", "-"), value)
        elif name == "argusgate_llm_quota_errors_total":
            _add(snap["llmQuotaErrorsByReason"], labels.get("reason", "-"), value)
        elif name == "argusgate_llm_failover_total":
            _add(snap["llmFailoverByReason"], labels.get("reason", "-"), value)
        elif name == "argusgate_llm_accounting_total":
            _add(snap["llmAccountingByResult"], labels.get("result", "-"), value)
        elif name == "argusgate_llm_streams_active":
            snap["llmStreamsActive"] += value
        elif name == "argusgate_service_instances":
            key = labels.get("service", "-") + "/" + labels.get("state", "-")
            _add(snap["serviceInstances"], key, value)
        elif name == "jvm_memory_used_bytes":
            area = labels.get("area", "")
            if area == "heap":
                snap["jvmHeapUsedBytes"] += value
            elif area == "nonheap":
                snap["jvmNonHeapUsedBytes"] += value
        elif name == "jvm_memory_max_bytes":
            if labels.get("area") == "heap" and value > 0:
                snap["jvmHeapMaxBytes"] += value
        elif name == "jvm_gc_pause_seconds_count":
            snap["jvmGcPauseCount"] += value
        elif name == "jvm_gc_pause_seconds_sum":
            snap["jvmGcPauseSeconds"] += value
        elif name == "jvm_threads_live_threads":
            snap["jvmThreadsLive"] += value
        elif name == "jvm_threads_daemon_threads":
            snap["jvmThreadsDaemon"] += value
        elif name == "process_cpu_usage":
            snap["processCpuUsage"] = value
        elif name == "system_cpu_usage":
            snap["systemCpuUsage"] = value
    return snap


def _subtract_maps(after: Dict[str, float], before: Dict[str, float]) -> Dict[str, float]:
    keys = sorted(set(after) | set(before))
    return {key: round(after.get(key, 0.0) - before.get(key, 0.0), 6)
            for key in keys if abs(after.get(key, 0.0) - before.get(key, 0.0)) >= 1e-9}


def gateway_metrics_delta(before: Dict[str, Any], after: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "httpRequests": round(after["httpRequests"] - before["httpRequests"], 6),
        "httpByStatus": _subtract_maps(after["httpByStatus"], before["httpByStatus"]),
        "httpByRoute": _subtract_maps(after["httpByRoute"], before["httpByRoute"]),
        "httpByOutcome": _subtract_maps(after["httpByOutcome"], before["httpByOutcome"]),
        "upstreamAttempts": round(after["upstreamAttempts"] - before["upstreamAttempts"], 6),
        "upstreamAttemptsByResult": _subtract_maps(
            after["upstreamAttemptsByResult"], before["upstreamAttemptsByResult"]),
        "retries": round(after["retries"] - before["retries"], 6),
        "rateLimitByOutcome": _subtract_maps(
            after["rateLimitByOutcome"], before["rateLimitByOutcome"]),
        "llmCompletedCount": round(
            after["llmCompletedCount"] - before["llmCompletedCount"], 6),
        "llmCompletedByResult": _subtract_maps(
            after["llmCompletedByResult"], before["llmCompletedByResult"]),
        "llmFirstByteCount": round(
            after["llmFirstByteCount"] - before["llmFirstByteCount"], 6),
        "llmStreamDurationByResult": _subtract_maps(
            after["llmStreamDurationByResult"], before["llmStreamDurationByResult"]),
        "llmTokensByKind": _subtract_maps(
            after["llmTokensByKind"], before["llmTokensByKind"]),
        "llmCostMicrounits": round(
            after["llmCostMicrounits"] - before["llmCostMicrounits"], 6),
        "llmQuotaByResult": _subtract_maps(
            after["llmQuotaByResult"], before["llmQuotaByResult"]),
        "llmQuotaErrorsByReason": _subtract_maps(
            after["llmQuotaErrorsByReason"], before["llmQuotaErrorsByReason"]),
        "llmFailoverByReason": _subtract_maps(
            after["llmFailoverByReason"], before["llmFailoverByReason"]),
        "llmAccountingByResult": _subtract_maps(
            after["llmAccountingByResult"], before["llmAccountingByResult"]),
        "llmStreamsActiveEnd": round(after["llmStreamsActive"], 6),
        "serviceInstancesEnd": {k: round(v, 3) for k, v in after["serviceInstances"].items()},
        "jvmGcPauseCountDelta": round(
            after["jvmGcPauseCount"] - before["jvmGcPauseCount"], 6),
        "jvmGcPauseSecondsDelta": round(
            after["jvmGcPauseSeconds"] - before["jvmGcPauseSeconds"], 6),
        "jvmHeapUsedBytesEnd": round(after["jvmHeapUsedBytes"], 3),
        "jvmHeapMaxBytes": round(after["jvmHeapMaxBytes"], 3),
        "jvmNonHeapUsedBytesEnd": round(after["jvmNonHeapUsedBytes"], 3),
        "jvmThreadsLiveEnd": round(after["jvmThreadsLive"], 3),
        "jvmThreadsDaemonEnd": round(after["jvmThreadsDaemon"], 3),
        "processCpuUsageGauge": round(after["processCpuUsage"], 6),
    }


def parse_cgroup(text: str) -> Dict[str, Any]:
    result: Dict[str, Any] = {
        "cpuUsec": 0,
        "memoryCurrentBytes": 0,
        "memoryPeakBytes": 0,
        "tcpInuse": 0,
        "tcpAlloc": 0,
        "socketsUsed": 0,
    }
    sections = text.split("__MEM__")
    cpu_part = sections[0] if sections else ""
    match = re.search(r"usage_usec\s+(\d+)", cpu_part)
    if match:
        result["cpuUsec"] = int(match.group(1))
    if len(sections) > 1:
        rest = sections[1].split("__SOCK__")
        mem_lines = [line.strip() for line in rest[0].splitlines() if line.strip().isdigit()]
        if len(mem_lines) >= 1:
            result["memoryCurrentBytes"] = int(mem_lines[0])
        if len(mem_lines) >= 2:
            result["memoryPeakBytes"] = int(mem_lines[1])
        sock_part = rest[1] if len(rest) > 1 else ""
        tcp = re.search(r"TCP:\s+inuse\s+(\d+)\s+orphan\s+\d+\s+tw\s+\d+\s+alloc\s+(\d+)", sock_part)
        if tcp:
            result["tcpInuse"] = int(tcp.group(1))
            result["tcpAlloc"] = int(tcp.group(2))
        sockets = re.search(r"sockets:\s+used\s+(\d+)", sock_part)
        if sockets:
            result["socketsUsed"] = int(sockets.group(1))
    return result


def container_runtime(cid: str) -> Dict[str, Any]:
    text = docker(
        [
            "exec", cid, "sh", "-c",
            "cat /sys/fs/cgroup/cpu.stat 2>/dev/null; echo __MEM__; "
            "cat /sys/fs/cgroup/memory.current 2>/dev/null; "
            "cat /sys/fs/cgroup/memory.peak 2>/dev/null; echo __SOCK__; "
            "cat /proc/net/sockstat 2>/dev/null",
        ],
        check=False,
        timeout=10.0,
    )
    return parse_cgroup(text)


def redis_info(cid: str) -> Dict[str, float]:
    text = docker(
        [
            "exec", cid, "sh", "-c",
            'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli INFO stats clients memory',
        ],
        check=False,
        timeout=10.0,
    )
    wanted = {
        "total_commands_processed",
        "instantaneous_ops_per_sec",
        "keyspace_hits",
        "keyspace_misses",
        "expired_keys",
        "evicted_keys",
        "rejected_connections",
        "connected_clients",
        "used_memory",
        "used_memory_peak",
        "total_net_input_bytes",
        "total_net_output_bytes",
    }
    result: Dict[str, float] = {}
    for line in text.splitlines():
        if ":" not in line:
            continue
        key, value = line.split(":", 1)
        key = key.strip()
        if key in wanted:
            try:
                result[key] = float(value.strip())
            except ValueError:
                continue
    return result


def fake_state(name: str, **fields: Any) -> None:
    base = FAKE_PRIMARY_URL if name == "primary" else FAKE_FALLBACK_URL
    form: Dict[str, str] = {}
    for key, value in fields.items():
        if isinstance(value, bool):
            form[key] = "true" if value else "false"
        else:
            form[key] = str(value)
    encoded = urllib.parse.urlencode(form).encode("utf-8")
    response = request("POST", base + "/_drill/state", {"Content-Type": "application/x-www-form-urlencoded"},
                       encoded, timeout=5.0)
    if response["status"] != 200:
        raise DrillError(f"fake provider state failed status={response['status']}")


def fake_reset(name: str, mode: str = "all") -> None:
    base = FAKE_PRIMARY_URL if name == "primary" else FAKE_FALLBACK_URL
    response = request("POST", base + "/_drill/reset", {"Content-Type": "text/plain"},
                       mode.encode("utf-8"), timeout=5.0)
    if response["status"] != 200:
        raise DrillError(f"fake provider reset failed status={response['status']}")


def fake_stats(name: str) -> Dict[str, Any]:
    base = FAKE_PRIMARY_URL if name == "primary" else FAKE_FALLBACK_URL
    response = http_json("GET", base + "/_drill/stats", timeout=5.0)
    if response["status"] != 200 or not isinstance(response["json"], dict):
        raise DrillError(f"fake provider stats failed status={response['status']}")
    return response["json"]


def model_counters(stats: Dict[str, Any], model: str) -> Dict[str, int]:
    models = stats.get("models") if isinstance(stats.get("models"), dict) else {}
    entry = models.get(model) if isinstance(models.get(model), dict) else {}
    keys = ("requests", "completed", "first_event_written", "first_byte_written",
            "dropped_before_first_event", "disconnected_after_events", "failed_status", "cancelled")
    return {key: int(entry.get(key, 0)) for key in keys}


def runtime_snapshot(project: str) -> Dict[str, Any]:
    services = ("gateway-core", "demo-provider-a", "demo-provider-b", "redis",
                "fake-llm-primary", "fake-llm-fallback")
    snapshot: Dict[str, Any] = {"containers": {}, "providedAt": round(time.time(), 3)}
    cid_by_service: Dict[str, str] = {}
    for service in services:
        cid = container_id(project, service)
        if not cid:
            continue
        cid_by_service[service] = cid
        snapshot["containers"][service] = container_runtime(cid)
    if "redis" in cid_by_service:
        snapshot["redis"] = redis_info(cid_by_service["redis"])
    try:
        snapshot["fake"] = {"primary": fake_stats("primary"), "fallback": fake_stats("fallback")}
    except Exception as exc:
        snapshot["fake"] = {"error": type(exc).__name__}
    return snapshot


def resource_delta(before: Dict[str, Any], after: Dict[str, Any], elapsed: float) -> Dict[str, Any]:
    safe_elapsed = max(elapsed, 1e-6)
    containers: Dict[str, Any] = {}
    for service, before_c in before.get("containers", {}).items():
        after_c = after.get("containers", {}).get(service)
        if not after_c:
            continue
        cpu_cores = (after_c["cpuUsec"] - before_c["cpuUsec"]) / 1_000_000.0 / safe_elapsed
        containers[service] = {
            "cpuCores": round(cpu_cores, 4),
            "cpuPercentOfHost": round(cpu_cores / CPU_COUNT * 100.0, 3),
            "memoryStartBytes": before_c["memoryCurrentBytes"],
            "memoryEndBytes": after_c["memoryCurrentBytes"],
            "memoryDeltaBytes": after_c["memoryCurrentBytes"] - before_c["memoryCurrentBytes"],
            "memoryPeakBytes": after_c["memoryPeakBytes"],
            "tcpInuse": after_c["tcpInuse"],
            "tcpAlloc": after_c["tcpAlloc"],
            "socketsUsed": after_c["socketsUsed"],
        }
    redis_before = before.get("redis") or {}
    redis_after = after.get("redis") or {}
    redis_delta: Dict[str, Any] = {}
    for key in sorted(set(redis_before) | set(redis_after)):
        delta = redis_after.get(key, 0.0) - redis_before.get(key, 0.0)
        if key in ("connected_clients", "used_memory", "used_memory_peak"):
            redis_delta[key + "End"] = redis_after.get(key, 0.0)
        else:
            redis_delta[key + "Delta"] = delta
    fake_delta: Dict[str, Any] = {}
    for provider in ("primary", "fallback"):
        before_f = (before.get("fake") or {}).get(provider)
        after_f = (after.get("fake") or {}).get(provider)
        if not isinstance(before_f, dict) or not isinstance(after_f, dict):
            continue
        entry: Dict[str, Any] = {}
        for key in ("requests", "active_requests", "unauthorized_requests"):
            entry[key + "Delta"] = int(after_f.get(key, 0)) - int(before_f.get(key, 0))
        entry["activeRequestsEnd"] = int(after_f.get("active_requests", 0))
        model_values: Dict[str, Any] = {}
        models_b = before_f.get("models") if isinstance(before_f.get("models"), dict) else {}
        models_a = after_f.get("models") if isinstance(after_f.get("models"), dict) else {}
        for model in sorted(set(models_b) | set(models_a)):
            mb = model_counters(before_f, model)
            ma = model_counters(after_f, model)
            model_values[model] = {k: ma[k] - mb[k] for k in mb}
        entry["modelsDelta"] = model_values
        fake_delta[provider] = entry
    return {"containers": containers, "redis": redis_delta, "providers": fake_delta}


# ---------------------------------------------------------------------------
# statistics helpers


def latency_stats(values: List[float]) -> Dict[str, Any]:
    if not values:
        return {"count": 0, "minMs": None, "meanMs": None, "p50Ms": None,
                "p95Ms": None, "p99Ms": None, "maxMs": None}
    ordered = sorted(values)

    def rank(percent: float) -> float:
        index = max(0, int((percent / 100.0) * len(ordered) + 0.999999) - 1)
        return ordered[min(index, len(ordered) - 1)]

    return {
        "count": len(ordered),
        "minMs": round(ordered[0], 3),
        "meanMs": round(statistics.fmean(ordered), 3),
        "p50Ms": round(rank(50), 3),
        "p95Ms": round(rank(95), 3),
        "p99Ms": round(rank(99), 3),
        "maxMs": round(ordered[-1], 3),
    }


def median_or_none(values: List[float]) -> Optional[float]:
    if not values:
        return None
    return round(statistics.median(values), 3)


def summarize_http_result(
    latencies: List[float],
    status_counts: Dict[str, int],
    error_categories: Dict[str, int],
    error_types: Dict[str, int],
    response_bytes: List[int],
    elapsed: float,
    expected_statuses: Tuple[int, ...],
    samples: Optional[List[Dict[str, Any]]] = None,
) -> Dict[str, Any]:
    completed = sum(status_counts.values())
    errors = sum(error_categories.values())
    expected_count = sum(count for status, count in status_counts.items()
                         if status.isdigit() and int(status) in expected_statuses)
    success_2xx = sum(count for status, count in status_counts.items()
                      if status.isdigit() and 200 <= int(status) < 300)
    rejected_429 = status_counts.get("429", 0)
    result: Dict[str, Any] = {
        "elapsedSeconds": round(elapsed, 4),
        "completedRequests": completed,
        "attemptedRequests": completed + errors,
        "throughputRps": round(completed / max(elapsed, 1e-6), 3),
        "success2xx": success_2xx,
        "rejected429": rejected_429,
        "expectedStatusCount": expected_count,
        "unexpectedStatusCount": completed - expected_count,
        "timeoutCount": error_categories.get("timeout", 0),
        "connectionErrorCount": error_categories.get("connection", 0),
        "protocolErrorCount": error_categories.get("protocol", 0),
        "otherErrorCount": error_categories.get("other", 0),
        "statusCounts": dict(sorted(status_counts.items())),
        "errorCategories": error_categories,
        "errorTypes": error_types,
        "latency": latency_stats(latencies),
        "responseBytesMean": round(statistics.fmean(response_bytes), 2) if response_bytes else 0,
        "responseBytesMax": max(response_bytes) if response_bytes else 0,
    }
    if samples is not None:
        result["samples"] = samples
    return result


# ---------------------------------------------------------------------------
# load generators


def run_http_load(
    url: str,
    method: str,
    headers: Dict[str, str],
    body: Optional[bytes],
    concurrency: int,
    duration: float,
    expected_statuses: Tuple[int, ...],
    timeout: float = 15.0,
    collect_samples: bool = False,
    on_start: Optional[Callable[[float], None]] = None,
) -> Dict[str, Any]:
    parsed = urllib.parse.urlsplit(url)
    host = parsed.hostname or "127.0.0.1"
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    path = parsed.path or "/"
    if parsed.query:
        path += "?" + parsed.query
    request_headers = dict(headers)
    if body is not None:
        request_headers.setdefault("Content-Type", "application/json")
    barrier = threading.Barrier(concurrency + 1)
    start_event = threading.Event()
    control = {"deadline": 0.0, "base": 0.0}
    workers: List[Dict[str, Any]] = [
        {"latencies": [], "statuses": {}, "categories": {}, "types": {},
         "responseBytes": [], "samples": [] if collect_samples else None}
        for _ in range(concurrency)
    ]

    def worker(index: int) -> None:
        data = workers[index]
        connection: Optional[http.client.HTTPConnection] = None
        try:
            barrier.wait()
            start_event.wait()
            deadline = control["deadline"]
            base = control["base"]
            while time.perf_counter() < deadline:
                started = time.perf_counter()
                try:
                    if connection is None:
                        connection = http.client.HTTPConnection(host, port, timeout=timeout)
                    connection.request(method, path, body=body, headers=request_headers)
                    response = connection.getresponse()
                    status = response.status
                    raw = response.read(2 * 1024 * 1024)
                    if response.will_close:
                        connection.close()
                        connection = None
                    finished = time.perf_counter()
                    latency_ms = (finished - started) * 1000.0
                    data["latencies"].append(latency_ms)
                    key = str(status)
                    data["statuses"][key] = data["statuses"].get(key, 0) + 1
                    data["responseBytes"].append(len(raw))
                    if data["samples"] is not None:
                        data["samples"].append({
                            "startMs": round((started - base) * 1000.0, 3),
                            "latencyMs": round(latency_ms, 3),
                            "status": status,
                        })
                except Exception as exc:  # noqa: BLE001 - client errors are recorded, not fatal
                    if isinstance(exc, (socket.timeout, TimeoutError)):
                        category = "timeout"
                    elif isinstance(exc, (ConnectionError, http.client.RemoteDisconnected,
                                          http.client.IncompleteRead, BrokenPipeError)):
                        category = "connection"
                    elif isinstance(exc, http.client.HTTPException):
                        category = "protocol"
                    else:
                        category = "other"
                    data["categories"][category] = data["categories"].get(category, 0) + 1
                    name = type(exc).__name__
                    data["types"][name] = data["types"].get(name, 0) + 1
                    if connection is not None:
                        try:
                            connection.close()
                        except Exception:  # noqa: BLE001
                            pass
                        connection = None
        finally:
            if connection is not None:
                try:
                    connection.close()
                except Exception:  # noqa: BLE001
                    pass

    threads = [threading.Thread(target=worker, args=(i,), daemon=True, name=f"bench-http-{i}")
               for i in range(concurrency)]
    for thread in threads:
        thread.start()
    barrier.wait()
    start = time.perf_counter()
    control["base"] = start
    control["deadline"] = start + duration
    start_event.set()
    if on_start is not None:
        on_start(start)
    for thread in threads:
        thread.join(timeout=duration + timeout + 5.0)
    elapsed = time.perf_counter() - start
    latencies: List[float] = []
    statuses: Dict[str, int] = {}
    categories: Dict[str, int] = {}
    types: Dict[str, int] = {}
    response_bytes: List[int] = []
    samples: Optional[List[Dict[str, Any]]] = [] if collect_samples else None
    for data in workers:
        latencies.extend(data["latencies"])
        response_bytes.extend(data["responseBytes"])
        for key, value in data["statuses"].items():
            statuses[key] = statuses.get(key, 0) + value
        for key, value in data["categories"].items():
            categories[key] = categories.get(key, 0) + value
        for key, value in data["types"].items():
            types[key] = types.get(key, 0) + value
        if samples is not None and data["samples"] is not None:
            samples.extend(data["samples"])
    return summarize_http_result(
        latencies, statuses, categories, types, response_bytes, elapsed,
        expected_statuses, samples)


def sse_stream_once(host: str, port: int, path: str, headers: Dict[str, str],
                    body: bytes, timeout: float) -> Dict[str, Any]:
    record: Dict[str, Any] = {
        "status": None,
        "deployment": None,
        "headersMs": None,
        "firstEventMs": None,
        "intervalMs": [],
        "contentEvents": 0,
        "done": False,
        "usage": False,
        "totalMs": None,
        "error": None,
    }
    connection: Optional[http.client.HTTPConnection] = None
    started = time.perf_counter()
    try:
        connection = http.client.HTTPConnection(host, port, timeout=timeout)
        connection.request("POST", path, body=body, headers=headers)
        response = connection.getresponse()
        record["status"] = response.status
        record["deployment"] = response.getheader("x-argusgate-deployment")
        record["headersMs"] = round((time.perf_counter() - started) * 1000.0, 3)
        if response.status != 200:
            response.read(4096)
            record["error"] = f"http_{response.status}"
            record["totalMs"] = round((time.perf_counter() - started) * 1000.0, 3)
            return record
        last_content: Optional[float] = None
        while True:
            line = response.readline()
            if not line:
                break
            now = time.perf_counter()
            if not line.startswith(b"data:"):
                continue
            payload = line[5:].strip()
            if payload == b"[DONE]":
                record["done"] = True
                break
            try:
                parsed = json.loads(payload)
            except Exception:  # noqa: BLE001
                continue
            if isinstance(parsed, dict) and isinstance(parsed.get("usage"), dict):
                record["usage"] = True
            choices = parsed.get("choices") if isinstance(parsed, dict) else None
            if isinstance(choices, list) and choices:
                first = choices[0] if isinstance(choices[0], dict) else {}
                delta = first.get("delta") if isinstance(first.get("delta"), dict) else {}
                if "content" in delta:
                    if record["firstEventMs"] is None:
                        record["firstEventMs"] = round((now - started) * 1000.0, 3)
                    if last_content is not None:
                        record["intervalMs"].append(round((now - last_content) * 1000.0, 3))
                    last_content = now
                    record["contentEvents"] += 1
        record["totalMs"] = round((time.perf_counter() - started) * 1000.0, 3)
    except Exception as exc:  # noqa: BLE001
        record["error"] = type(exc).__name__
        record["totalMs"] = round((time.perf_counter() - started) * 1000.0, 3)
    finally:
        if connection is not None:
            try:
                connection.close()
            except Exception:  # noqa: BLE001
                pass
    return record


def sse_metrics_text() -> str:
    return gateway_metrics_text()


def run_sse_level(
    project: str,
    concurrency: int,
    events: int,
    interval_ms: int,
    timeout: float,
) -> Dict[str, Any]:
    key_header = os.environ.get("__ARGUSGATE_BENCH_KEY") or ""
    body = json.dumps({
        "model": "chat-default",
        "messages": [{"role": "user", "content": "014B sse benchmark"}],
        "max_completion_tokens": 16,
        "stream": True,
    }).encode("utf-8")
    headers = {
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
        "X-API-Key": key_header,
    }
    fake_reset("primary", "stats")
    fake_reset("fallback", "stats")
    before_metrics = gateway_metrics_snapshot()
    before_runtime = runtime_snapshot(project)
    barrier = threading.Barrier(concurrency + 1)
    start_event = threading.Event()
    records: List[Optional[Dict[str, Any]]] = [None] * concurrency

    def worker(index: int) -> None:
        try:
            barrier.wait()
            start_event.wait()
            records[index] = sse_stream_once("127.0.0.1", 8080, "/v1/chat/completions",
                                             headers, body, timeout)
        except Exception as exc:  # noqa: BLE001
            records[index] = {"status": None, "deployment": None, "headersMs": None,
                              "firstEventMs": None, "intervalMs": [], "contentEvents": 0,
                              "done": False, "usage": False, "totalMs": None,
                              "error": type(exc).__name__}

    threads = [threading.Thread(target=worker, args=(i,), daemon=True, name=f"bench-sse-{i}")
               for i in range(concurrency)]
    for thread in threads:
        thread.start()
    barrier.wait()
    start = time.perf_counter()
    start_event.set()
    stream_ms = max(250.0, events * interval_ms * 0.4)
    time.sleep(min(0.45, stream_ms / 1000.0))
    sample_time = time.perf_counter()
    gateway_cid = container_id(project, "gateway-core")
    mid_runtime = container_runtime(gateway_cid) if gateway_cid else {}
    mid_metrics_text = sse_metrics_text()
    mid_active = metric_value(mid_metrics_text, "argusgate_llm_streams_active")
    for thread in threads:
        thread.join(timeout=timeout + 5.0)
    elapsed = time.perf_counter() - start
    successful = 0
    failed = 0
    first_events: List[float] = []
    intervals: List[float] = []
    headers_ms: List[float] = []
    totals_ms: List[float] = []
    content_events = 0
    usage_events = 0
    done_streams = 0
    error_types: Dict[str, int] = {}
    for record in records:
        if not record or record.get("error") or record.get("status") != 200 or not record.get("done"):
            failed += 1
            name = (record or {}).get("error") or (f"http_{record.get('status')}" if record else "missing")
            error_types[str(name)] = error_types.get(str(name), 0) + 1
            continue
        successful += 1
        content_events += int(record.get("contentEvents", 0))
        if record.get("usage"):
            usage_events += 1
        if record.get("done"):
            done_streams += 1
        if record.get("firstEventMs") is not None:
            first_events.append(float(record["firstEventMs"]))
        intervals.extend(float(value) for value in record.get("intervalMs", []))
        if record.get("headersMs") is not None:
            headers_ms.append(float(record["headersMs"]))
        if record.get("totalMs") is not None:
            totals_ms.append(float(record["totalMs"]))
    try:
        wait_until(
            "active LLM streams back to zero",
            lambda: metric_value(gateway_metrics_text(), "argusgate_llm_streams_active") == 0,
            timeout=10.0,
            interval=0.2,
        )
        released = True
    except Exception:  # noqa: BLE001
        released = False
    after_metrics = gateway_metrics_snapshot()
    after_runtime = runtime_snapshot(project)
    provider_stats = model_counters(after_runtime.get("fake", {}).get("primary", {}), "model-a")
    before_gateway = before_runtime.get("containers", {}).get("gateway-core", {})
    after_gateway = after_runtime.get("containers", {}).get("gateway-core", {})
    mid_gateway = mid_runtime
    return {
        "level": concurrency,
        "elapsedSeconds": round(elapsed, 4),
        "successfulStreams": successful,
        "failedStreams": failed,
        "errorTypes": error_types,
        "contentEvents": content_events,
        "usageEvents": usage_events,
        "doneStreams": done_streams,
        "headersLatency": latency_stats(headers_ms),
        "firstEventLatency": latency_stats(first_events),
        "eventInterval": latency_stats(intervals),
        "totalDuration": latency_stats(totals_ms),
        "activeStreamsObserved": round(mid_active, 3),
        "activeStreamsAfter": round(after_metrics["llmStreamsActive"], 3),
        "activeStreamsReleased": released,
        "providerRequestCounters": provider_stats,
        "gatewayMemory": {
            "beforeBytes": before_gateway.get("memoryCurrentBytes"),
            "activeSampleBytes": mid_gateway.get("memoryCurrentBytes"),
            "activeSampleAtMs": round((sample_time - start) * 1000.0, 1),
            "afterBytes": after_gateway.get("memoryCurrentBytes"),
            "deltaActiveBytes": (
                mid_gateway.get("memoryCurrentBytes", 0) -
                before_gateway.get("memoryCurrentBytes", 0)
                if mid_gateway and before_gateway else None
            ),
            "peakBytes": after_gateway.get("memoryPeakBytes"),
        },
        "gatewaySocketsAfter": {
            "tcpInuse": after_gateway.get("tcpInuse"),
            "tcpAlloc": after_gateway.get("tcpAlloc"),
        },
        "gatewayMetricsDelta": gateway_metrics_delta(before_metrics, after_metrics),
        "resources": resource_delta(before_runtime, after_runtime, max(elapsed, 1e-6)),
    }


# ---------------------------------------------------------------------------
# scenario runner


def merge_url(base: str, path: str) -> str:
    return base.rstrip("/") + path


def build_bench_config(secrets_record: Dict[str, str]) -> Dict[str, Any]:
    config = render_base_config(secrets_record)
    model = llm_model(config, "chat-default")
    model["quota"]["token-limit"] = LLM_BENCH_QUOTA
    return config


def publish_timed(center: CenterClient, config: Dict[str, Any], reason: str,
                  idempotency_key: str, timeout: float = 45.0) -> Dict[str, Any]:
    started = time.perf_counter()
    draft = center.create_draft(config, reason, idempotency_key)
    draft_done = time.perf_counter()
    if draft["status"] != 201 or not isinstance(draft["json"], dict):
        raise DrillError(f"benchmark draft failed status={draft['status']} "
                         f"body={truncate(draft.get('text', ''), 300)}")
    version_id = str(draft["json"]["versionId"])
    view = center.publication()
    published = center.publish(version_id, int(view["stateRevision"]), reason,
                               idempotency_key + "-publish")
    if published["status"] != 202:
        raise DrillError(f"benchmark publish failed status={published['status']}")
    settled = center_wait_settled(center, timeout)
    confirmed = time.perf_counter()
    task = settled.get("task") or {}
    confirmed_version = (settled.get("confirmedVersion") or {}).get("versionId")
    if task.get("status") != "PUBLISHED" or confirmed_version != version_id:
        raise DrillError(
            f"benchmark publish did not confirm version={version_id} status={task.get('status')}")
    content = center.version_content(version_id)
    if content["status"] != 200:
        raise DrillError(f"benchmark version content failed status={content['status']}")
    sha = sha256_hex(content["text"])
    deadline = time.monotonic() + 30.0
    snapshot: Dict[str, Any] = {}
    while time.monotonic() < deadline:
        snapshot = gateway_snapshot()
        if snapshot.get("sourceRevision") == sha[:12]:
            break
        time.sleep(0.05)
    applied = time.perf_counter()
    if snapshot.get("sourceRevision") != sha[:12]:
        raise DrillError(
            f"benchmark gateway did not apply revision={sha[:12]} "
            f"actual={snapshot.get('sourceRevision')}")
    return {
        "versionId": version_id,
        "versionNumber": draft["json"].get("versionNumber"),
        "shaPrefix": sha[:12],
        "draftMs": round((draft_done - started) * 1000.0, 1),
        "confirmMs": round((confirmed - started) * 1000.0, 1),
        "settleMs": round((confirmed - draft_done) * 1000.0, 1),
        "applyMs": round((applied - started) * 1000.0, 1),
        "applyAfterConfirmMs": round((applied - confirmed) * 1000.0, 1),
        "gatewayConfigVersion": snapshot.get("configVersion"),
        "gatewaySourceRevision": snapshot.get("sourceRevision"),
        "stateRevision": settled.get("stateRevision"),
    }


def bench_context(project: str, env_path: Path, secrets_path: Path,
                  runtime_dir: Path) -> Dict[str, Any]:
    env = read_env_file(env_path)
    secrets = load_secrets(secrets_path)
    if not gateway_ready():
        raise DrillError("gateway readiness is not UP before benchmark")
    wait_until(
        "gateway service instances demo-provider=2",
        lambda: metric_value(gateway_metrics_text(), "argusgate_service_instances",
                             {"service": "demo-provider", "state": "available"}) == 2,
        timeout=30.0, interval=0.5,
    )
    wait_until(
        "gateway service instances demo-dubbo-provider=2",
        lambda: metric_value(gateway_metrics_text(), "argusgate_service_instances",
                             {"service": "demo-dubbo-provider", "state": "available"}) == 2,
        timeout=30.0, interval=0.5,
    )
    center = CenterClient(secrets["admin_token"], CENTER_URL)
    base_config = render_base_config(secrets)
    bench_config = build_bench_config(secrets)
    return {
        "project": project,
        "env": env,
        "secrets": secrets,
        "key_a": secrets["api_key_a"],
        "center": center,
        "base_config": base_config,
        "bench_config": bench_config,
        "runtime_dir": runtime_dir,
        "env_path": env_path,
        "secrets_path": secrets_path,
    }


def scenario_specs(key_a: str) -> Dict[str, Dict[str, Any]]:
    def headers() -> Dict[str, str]:
        return {"X-API-Key": key_a, "Accept": "application/json"}

    llm_body = json.dumps({
        "model": "chat-default",
        "messages": [{"role": "user", "content": "014B benchmark"}],
        "max_completion_tokens": 16,
    }).encode("utf-8")
    return {
        "direct-http": {
            "description": "直连 demo-provider-a HTTP echo，绕过网关（并发 2，避免同机 Python 客户端 CPU 饱和）",
            "kind": "http",
            "concurrency": 2,
            "method": "GET",
            "url": merge_url(DEMO_A_URL, "/echo"),
            "headers": {"Accept": "application/json"},
            "body": None,
            "expectedStatuses": (200,),
            "requestBytes": 0,
        },
        "gateway-http": {
            "description": "网关 HTTP 转发（鉴权、日志、指标开启，无限流）",
            "kind": "http",
            "concurrency": 4,
            "method": "GET",
            "url": merge_url(GATEWAY_URL, "/api/http/echo"),
            "headers": headers(),
            "body": None,
            "expectedStatuses": (200,),
            "requestBytes": 0,
        },
        "gateway-http-ratelimit": {
            "description": "网关 HTTP 转发 + Redis 令牌桶限流（容量足够）",
            "kind": "http",
            "concurrency": 4,
            "method": "GET",
            "url": merge_url(GATEWAY_URL, "/api/rate-bench/echo"),
            "headers": headers(),
            "body": None,
            "expectedStatuses": (200,),
            "requestBytes": 0,
        },
        "rate-limit-reject": {
            "description": "限流拒绝路径：容量 1 令牌耗尽后持续 429",
            "kind": "http",
            "concurrency": 4,
            "method": "GET",
            "url": merge_url(GATEWAY_URL, "/api/rate-reject/echo"),
            "headers": headers(),
            "body": None,
            "expectedStatuses": (429,),
            "requestBytes": 0,
        },
        "gateway-dubbo-echo": {
            "description": "网关 Dubbo 泛化调用 echo，固定 11 字节参数",
            "kind": "http",
            "concurrency": 4,
            "method": "POST",
            "url": merge_url(GATEWAY_URL, "/api/dubbo/echo"),
            "headers": headers(),
            "body": b'["bench"]',
            "expectedStatuses": (200,),
            "requestBytes": len(b'["bench"]'),
        },
        "llm-nonstream": {
            "description": "LLM 非流式请求经假 provider，固定 usage 10/5",
            "kind": "http",
            "concurrency": 4,
            "method": "POST",
            "url": merge_url(GATEWAY_URL, "/v1/chat/completions"),
            "headers": headers(),
            "body": llm_body,
            "expectedStatuses": (200,),
            "requestBytes": len(llm_body),
        },
        "sse-concurrency": {
            "description": "SSE 固定事件速率（10 事件/100ms）并发梯度",
            "kind": "sse",
            "levels": list(SSE_LEVELS),
            "events": SSE_EVENTS,
            "intervalMs": SSE_INTERVAL_MS,
            "requestBytes": len(json.dumps({
                "model": "chat-default",
                "messages": [{"role": "user", "content": "014B sse benchmark"}],
                "max_completion_tokens": 16,
                "stream": True,
            }).encode("utf-8")),
        },
        "config-hot-update": {
            "description": "配置热更新期间持续 HTTP 流量（每轮发布一个新版本）",
            "kind": "hot",
            "concurrency": 4,
            "method": "GET",
            "url": merge_url(GATEWAY_URL, "/api/http/echo"),
            "headers": headers(),
            "body": None,
            "expectedStatuses": (200,),
            "requestBytes": 0,
        },
    }


def prepare_scenario(name: str, ctx: Dict[str, Any]) -> None:
    if name == "llm-nonstream":
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5,
                   content_bytes=16, first_byte_delay_ms=0, event_interval_ms=0,
                   stream_events=2, heartbeat=False, disconnect_mode="NONE")
        fake_state("fallback", status=200, prompt_tokens=10, completion_tokens=5,
                   content_bytes=16, first_byte_delay_ms=0, event_interval_ms=0,
                   stream_events=2, heartbeat=False, disconnect_mode="NONE")
        fake_reset("primary", "stats")
        fake_reset("fallback", "stats")
    elif name == "sse-concurrency":
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5,
                   content_bytes=16, first_byte_delay_ms=0,
                   event_interval_ms=SSE_INTERVAL_MS, stream_events=SSE_EVENTS,
                   heartbeat=False, disconnect_mode="NONE")
        fake_state("fallback", status=200, prompt_tokens=10, completion_tokens=5,
                   content_bytes=16, first_byte_delay_ms=0,
                   event_interval_ms=SSE_INTERVAL_MS, stream_events=SSE_EVENTS,
                   heartbeat=False, disconnect_mode="NONE")


def execute_http_round(name: str, spec: Dict[str, Any], ctx: Dict[str, Any],
                       duration: float) -> Dict[str, Any]:
    if name == "llm-nonstream":
        fake_reset("primary", "stats")
        fake_reset("fallback", "stats")
    before_runtime = runtime_snapshot(ctx["project"])
    before_metrics = gateway_metrics_snapshot()
    cpu_before = time.process_time()
    result = run_http_load(
        spec["url"], spec["method"], spec["headers"], spec["body"],
        int(spec["concurrency"]), duration, tuple(spec["expectedStatuses"]),
    )
    elapsed = result["elapsedSeconds"]
    cpu_delta = time.process_time() - cpu_before
    after_runtime = runtime_snapshot(ctx["project"])
    after_metrics = gateway_metrics_snapshot()
    client_cpu_cores = cpu_delta / max(elapsed, 1e-6)
    valid = client_cpu_cores < CLIENT_CPU_SATURATION_CORES
    result.update({
        "valid": valid,
        "invalidReason": None if valid else "client_cpu_saturated",
        "clientCpuCores": round(client_cpu_cores, 4),
        "clientCpuPercentOfHost": round(client_cpu_cores / CPU_COUNT * 100.0, 3),
        "gatewayMetricsDelta": gateway_metrics_delta(before_metrics, after_metrics),
        "resources": resource_delta(before_runtime, after_runtime, max(elapsed, 1e-6)),
    })
    return result


def execute_sse_round(spec: Dict[str, Any], ctx: Dict[str, Any]) -> Dict[str, Any]:
    before_runtime = runtime_snapshot(ctx["project"])
    before_metrics = gateway_metrics_snapshot()
    cpu_before = time.process_time()
    wall_started = time.perf_counter()
    levels: Dict[str, Any] = {}
    for level in spec["levels"]:
        fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5,
                   content_bytes=16, first_byte_delay_ms=0,
                   event_interval_ms=spec["intervalMs"], stream_events=spec["events"],
                   heartbeat=False, disconnect_mode="NONE")
        levels[str(level)] = run_sse_level(
            ctx["project"], int(level), int(spec["events"]), int(spec["intervalMs"]),
            timeout=max(8.0, spec["events"] * spec["intervalMs"] / 1000.0 + 5.0),
        )
        time.sleep(0.15)
    elapsed = time.perf_counter() - wall_started
    cpu_delta = time.process_time() - cpu_before
    after_runtime = runtime_snapshot(ctx["project"])
    after_metrics = gateway_metrics_snapshot()
    client_cpu_cores = cpu_delta / max(elapsed, 1e-6)
    valid = client_cpu_cores < CLIENT_CPU_SATURATION_CORES
    return {
        "levels": levels,
        "elapsedSeconds": round(elapsed, 4),
        "valid": valid,
        "invalidReason": None if valid else "client_cpu_saturated",
        "clientCpuCores": round(client_cpu_cores, 4),
        "clientCpuPercentOfHost": round(client_cpu_cores / CPU_COUNT * 100.0, 3),
        "gatewayMetricsDelta": gateway_metrics_delta(before_metrics, after_metrics),
        "resources": resource_delta(before_runtime, after_runtime, max(elapsed, 1e-6)),
    }


def execute_hot_round(round_number: int, spec: Dict[str, Any], ctx: Dict[str, Any],
                      duration: float) -> Dict[str, Any]:
    config = copy.deepcopy(ctx["bench_config"])
    llm_model(config, "chat-default")["quota"]["token-limit"] = LLM_BENCH_QUOTA + round_number
    idempotency = f"bench-hot-{int(time.time() * 1000)}-{round_number}"
    phase: Dict[str, Any] = {"publish": None}
    holder: Dict[str, Any] = {}
    publish_delay = min(1.0, max(0.3, duration * 0.2))

    def publisher(base: float) -> None:
        try:
            time.sleep(publish_delay)
            phase["startMs"] = round((time.perf_counter() - base) * 1000.0, 1)
            result = publish_timed(ctx["center"], config,
                                   f"014B benchmark hot update round {round_number}", idempotency)
            phase["applyMs"] = round((time.perf_counter() - base) * 1000.0, 1)
            holder["result"] = result
        except Exception as exc:  # noqa: BLE001
            phase["error"] = type(exc).__name__
            phase["errorDetail"] = truncate(str(exc), 200)
            phase["applyMs"] = round((time.perf_counter() - base) * 1000.0, 1)

    def on_start(base: float) -> None:
        thread = threading.Thread(target=publisher, args=(base,), daemon=True,
                                  name="bench-hot-publisher")
        holder["thread"] = thread
        thread.start()

    before_runtime = runtime_snapshot(ctx["project"])
    before_metrics = gateway_metrics_snapshot()
    cpu_before = time.process_time()
    result = run_http_load(
        spec["url"], spec["method"], spec["headers"], spec["body"],
        int(spec["concurrency"]), duration, tuple(spec["expectedStatuses"]),
        collect_samples=True, on_start=on_start,
    )
    elapsed = result["elapsedSeconds"]
    thread = holder.get("thread")
    if thread is not None:
        thread.join(timeout=40.0)
    cpu_delta = time.process_time() - cpu_before
    after_runtime = runtime_snapshot(ctx["project"])
    after_metrics = gateway_metrics_snapshot()
    samples = result.pop("samples", [])
    start_ms = phase.get("startMs")
    apply_ms = phase.get("applyMs")
    window = []
    if start_ms is not None and apply_ms is not None:
        for sample in samples:
            if start_ms - 100.0 <= sample["startMs"] <= apply_ms + 750.0:
                window.append(sample)
    window_latencies = [float(s["latencyMs"]) for s in window]
    window_statuses: Dict[str, int] = {}
    for sample in window:
        key = str(sample.get("status"))
        window_statuses[key] = window_statuses.get(key, 0) + 1
    client_cpu_cores = cpu_delta / max(elapsed, 1e-6)
    valid = client_cpu_cores < CLIENT_CPU_SATURATION_CORES and "error" not in phase
    result.update({
        "valid": valid,
        "invalidReason": None if valid else (
            "client_cpu_saturated" if client_cpu_cores >= CLIENT_CPU_SATURATION_CORES
            else "publish_failed"),
        "clientCpuCores": round(client_cpu_cores, 4),
        "clientCpuPercentOfHost": round(client_cpu_cores / CPU_COUNT * 100.0, 3),
        "publish": {
            "delayMs": round(publish_delay * 1000.0, 1),
            "startMs": start_ms,
            "applyMs": apply_ms,
            "phaseError": phase.get("error"),
            "phaseErrorDetail": phase.get("errorDetail"),
            **holder.get("result", {}),
        },
        "publishWindow": {
            "requestCount": len(window),
            "statusCounts": dict(sorted(window_statuses.items())),
            "latency": latency_stats(window_latencies),
        },
        "gatewayMetricsDelta": gateway_metrics_delta(before_metrics, after_metrics),
        "resources": resource_delta(before_runtime, after_runtime, max(elapsed, 1e-6)),
    })
    return result


def median_http_rounds(rounds: List[Dict[str, Any]]) -> Dict[str, Any]:
    valid = [r for r in rounds if r.get("valid")]
    if not valid:
        return {"validRounds": 0, "totalRounds": len(rounds)}
    throughput = [r["throughputRps"] for r in valid]
    lat_keys = ("meanMs", "p50Ms", "p95Ms", "p99Ms", "maxMs")
    result: Dict[str, Any] = {
        "validRounds": len(valid),
        "totalRounds": len(rounds),
        "throughputRpsMedian": median_or_none(throughput),
        "throughputRpsMin": round(min(throughput), 3),
        "throughputRpsMax": round(max(throughput), 3),
        "latencyMedian": {key: median_or_none([r["latency"][key] for r in valid
                                               if r["latency"].get(key) is not None])
                          for key in lat_keys},
        "completedRequestsMedian": median_or_none([r["completedRequests"] for r in valid]),
        "expectedStatusMedian": median_or_none([r["expectedStatusCount"] for r in valid]),
        "timeoutMedian": median_or_none([r["timeoutCount"] for r in valid]),
        "connectionErrorMedian": median_or_none([r["connectionErrorCount"] for r in valid]),
        "clientCpuCoresMedian": median_or_none([r["clientCpuCores"] for r in valid]),
        "gatewayCpuCoresMedian": median_or_none([
            r["resources"]["containers"].get("gateway-core", {}).get("cpuCores", 0.0)
            for r in valid
        ]),
        "gatewayMemoryEndBytesMedian": median_or_none([
            r["resources"]["containers"].get("gateway-core", {}).get("memoryEndBytes", 0)
            for r in valid
        ]),
    }
    if "publish" in valid[0]:
        result["publish"] = {
            "draftMsMedian": median_or_none([r["publish"].get("draftMs") for r in valid
                                             if r["publish"].get("draftMs") is not None]),
            "confirmMsMedian": median_or_none([r["publish"].get("confirmMs") for r in valid
                                               if r["publish"].get("confirmMs") is not None]),
            "applyMsMedian": median_or_none([r["publish"].get("applyMs") for r in valid
                                             if r["publish"].get("applyMs") is not None]),
            "windowP95MsMedian": median_or_none([
                r["publishWindow"]["latency"]["p95Ms"] for r in valid
                if r["publishWindow"]["latency"].get("p95Ms") is not None
            ]),
            "windowMaxMsMedian": median_or_none([
                r["publishWindow"]["latency"]["maxMs"] for r in valid
                if r["publishWindow"]["latency"].get("maxMs") is not None
            ]),
        }
    return result


def median_sse_rounds(rounds: List[Dict[str, Any]], levels: List[int]) -> Dict[str, Any]:
    valid = [r for r in rounds if r.get("valid")]
    if not valid:
        return {"validRounds": 0, "totalRounds": len(rounds)}
    summary: Dict[str, Any] = {
        "validRounds": len(valid),
        "totalRounds": len(rounds),
        "clientCpuCoresMedian": median_or_none([r["clientCpuCores"] for r in valid]),
        "gatewayCpuCoresMedian": median_or_none([
            r["resources"]["containers"].get("gateway-core", {}).get("cpuCores", 0.0)
            for r in valid
        ]),
        "levels": {},
    }
    for level in levels:
        key = str(level)
        rows = [r["levels"][key] for r in valid if key in r.get("levels", {})]
        if not rows:
            continue
        summary["levels"][key] = {
            "successfulStreamsMedian": median_or_none([r["successfulStreams"] for r in rows]),
            "failedStreamsMedian": median_or_none([r["failedStreams"] for r in rows]),
            "firstEventMeanMsMedian": median_or_none(
                [r["firstEventLatency"]["meanMs"] for r in rows
                 if r["firstEventLatency"].get("meanMs") is not None]),
            "firstEventP95MsMedian": median_or_none(
                [r["firstEventLatency"]["p95Ms"] for r in rows
                 if r["firstEventLatency"].get("p95Ms") is not None]),
            "firstEventMaxMsMedian": median_or_none(
                [r["firstEventLatency"]["maxMs"] for r in rows
                 if r["firstEventLatency"].get("maxMs") is not None]),
            "eventIntervalMeanMsMedian": median_or_none(
                [r["eventInterval"]["meanMs"] for r in rows
                 if r["eventInterval"].get("meanMs") is not None]),
            "eventIntervalP95MsMedian": median_or_none(
                [r["eventInterval"]["p95Ms"] for r in rows
                 if r["eventInterval"].get("p95Ms") is not None]),
            "eventIntervalMaxMsMedian": median_or_none(
                [r["eventInterval"]["maxMs"] for r in rows
                 if r["eventInterval"].get("maxMs") is not None]),
            "activeStreamsObservedMedian": median_or_none(
                [r["activeStreamsObserved"] for r in rows]),
            "activeStreamsAfterMedian": median_or_none([r["activeStreamsAfter"] for r in rows]),
            "activeStreamsReleasedRounds": sum(1 for r in rows if r["activeStreamsReleased"]),
            "activeSampleMemoryDeltaBytesMedian": median_or_none([
                r["gatewayMemory"]["deltaActiveBytes"] for r in rows
                if r["gatewayMemory"].get("deltaActiveBytes") is not None
            ]),
            "gatewayMemoryAfterBytesMedian": median_or_none([
                r["gatewayMemory"]["afterBytes"] for r in rows
                if r["gatewayMemory"].get("afterBytes") is not None
            ]),
        }
    return summary


def collect_environment(project: str, ctx: Dict[str, Any], rounds: int,
                        duration: float, warmup: float) -> Dict[str, Any]:
    def safe_output(args: List[str], timeout: float = 5.0) -> Optional[str]:
        try:
            completed = subprocess.run(
                args, capture_output=True, text=True, timeout=timeout, check=False)
            return completed.stdout.strip() if completed.returncode == 0 else None
        except Exception:  # noqa: BLE001
            return None

    cpu_model = None
    try:
        with open("/proc/cpuinfo", "r", encoding="utf-8") as handle:
            for line in handle:
                if line.startswith("model name"):
                    cpu_model = line.split(":", 1)[1].strip()
                    break
    except OSError:
        pass
    mem_total_kb = None
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as handle:
            for line in handle:
                if line.startswith("MemTotal:"):
                    mem_total_kb = int(line.split()[1])
                    break
    except (OSError, ValueError):
        pass
    os_release = {}
    try:
        with open("/etc/os-release", "r", encoding="utf-8") as handle:
            for line in handle:
                if "=" in line:
                    key, value = line.strip().split("=", 1)
                    os_release[key] = value.strip('"')
    except OSError:
        pass
    image_versions = {}
    for image in ("argusgate/gateway-core:0.1.0-SNAPSHOT",
                  "argusgate/gateway-center:0.1.0-SNAPSHOT",
                  "argusgate/demo-provider:0.1.0-SNAPSHOT",
                  "argusgate/fake-llm:0.1.0-SNAPSHOT"):
        image_id = safe_output(["docker", "image", "inspect", "--format", "{{.Id}}", image])
        if image_id:
            image_versions[image] = image_id.split(":")[-1][:12]
    limits = {}
    for service in ("gateway-core", "gateway-center", "demo-provider-a", "demo-provider-b",
                    "redis", "postgres", "prometheus", "nacos",
                    "fake-llm-primary", "fake-llm-fallback"):
        cid = container_id(project, service)
        if not cid:
            continue
        raw = safe_output(["docker", "inspect", "--format",
                           "{{.HostConfig.NanoCpus}} {{.HostConfig.Memory}}", cid])
        if raw:
            parts = raw.split()
            if len(parts) == 2 and parts[0].isdigit() and parts[1].isdigit():
                limits[service] = {
                    "nanoCpus": int(parts[0]) or None,
                    "memoryBytes": int(parts[1]) or None,
                }
    gateway_java = None
    cid = container_id(project, "gateway-core")
    if cid:
        gateway_java = safe_output(
            ["docker", "exec", cid, "sh", "-c", "java -version 2>&1 | head -n 1"])
    gateway_cmdline = None
    if cid:
        raw_cmdline = safe_output(["docker", "exec", cid, "sh", "-c",
                                   "tr '\\0' ' ' < /proc/1/cmdline"])
        if raw_cmdline:
            gateway_cmdline = re.sub(
                r"(?i)((?:password|token|secret|api[_-]?key)\s*[=:]\s*)\S+", r"\1<redacted>",
                raw_cmdline)
    repo_root = Path(__file__).resolve().parents[2]
    commit = os.environ.get("ARGUSGATE_BENCH_COMMIT") or safe_output(
        ["git", "-C", str(repo_root), "rev-parse", "--short", "HEAD"])
    dirty = safe_output(["git", "-C", str(repo_root), "status", "--porcelain"])
    return {
        "host": {
            "os": os_release.get("PRETTY_NAME"),
            "kernel": platform.release(),
            "cpuModel": cpu_model,
            "cpuCount": CPU_COUNT,
            "memoryTotalBytes": mem_total_kb * 1024 if mem_total_kb else None,
            "boundary": "shared cloud server (4 vCPU class); client and server share CPU/loopback",
        },
        "git": {"commit": commit, "workingTreeDirty": bool(dirty)},
        "images": image_versions,
        "javaVersion": (gateway_java.splitlines()[0] if gateway_java else None),
        "gatewayContainerCommand": gateway_cmdline,
        "composeLimits": limits,
        "benchmarkMethod": {
            "runner": "Python 3 stdlib threads + http.client keep-alive (closed loop)",
            "rounds": rounds,
            "warmupSeconds": warmup,
            "durationSeconds": duration,
            "sseLevels": list(SSE_LEVELS),
            "sseEvents": SSE_EVENTS,
            "sseIntervalMs": SSE_INTERVAL_MS,
            "percentile": "nearest-rank (ceil(p*n)-1)",
            "latencyScope": "completed responses only; timeouts/connection errors counted separately",
            "invalidRoundRule": f"clientCpuCores >= {CLIENT_CPU_SATURATION_CORES} or config publish failed",
            "loadTarget": "only this drill gateway and its local demo/provider containers",
            "quotaConfig": "chat-default token-limit raised to 1e9 during benchmark via center public API",
        },
    }


def run_scenario(name: str, spec: Dict[str, Any], ctx: Dict[str, Any],
                 rounds: int, duration: float, warmup: float) -> Dict[str, Any]:
    out(f"[bench] scenario={name} rounds={rounds} duration={duration}s warmup={warmup}s")
    prepare_scenario(name, ctx)
    scenario: Dict[str, Any] = {
        "name": name,
        "description": spec["description"],
        "config": {key: value for key, value in spec.items()
                   if key not in ("headers", "body", "url")},
        "warmup": None,
        "rounds": [],
        "median": None,
    }
    if spec["kind"] == "http":
        if warmup > 0:
            warm = execute_http_round(name, spec, ctx, warmup)
            scenario["warmup"] = {
                "throughputRps": warm["throughputRps"],
                "completedRequests": warm["completedRequests"],
                "expectedStatusCount": warm["expectedStatusCount"],
                "clientCpuCores": warm["clientCpuCores"],
            }
            out(f"[bench] {name} warmup rps={warm['throughputRps']} "
                f"expected={warm['expectedStatusCount']} clientCpu={warm['clientCpuCores']}")
        for index in range(1, rounds + 1):
            if name == "llm-nonstream":
                fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5,
                           content_bytes=16, first_byte_delay_ms=0, event_interval_ms=0,
                           stream_events=2, heartbeat=False, disconnect_mode="NONE")
            record = execute_http_round(name, spec, ctx, duration)
            record["round"] = index
            scenario["rounds"].append(record)
            out(f"[bench] {name} round={index} rps={record['throughputRps']} "
                f"p50={record['latency']['p50Ms']} p95={record['latency']['p95Ms']} "
                f"p99={record['latency']['p99Ms']} max={record['latency']['maxMs']} "
                f"statuses={record['statusCounts']} valid={record['valid']} "
                f"clientCpu={record['clientCpuCores']}")
        scenario["median"] = median_http_rounds(scenario["rounds"])
    elif spec["kind"] == "sse":
        if warmup > 0:
            warm_spec = dict(spec)
            warm_spec["levels"] = [2]
            warm = execute_sse_round(warm_spec, ctx)
            scenario["warmup"] = {
                "levels": ["2"],
                "successfulStreams": warm["levels"]["2"]["successfulStreams"],
                "firstEventMeanMs": warm["levels"]["2"]["firstEventLatency"]["meanMs"],
                "clientCpuCores": warm["clientCpuCores"],
            }
            out(f"[bench] {name} warmup successful={warm['levels']['2']['successfulStreams']} "
                f"firstEventMeanMs={warm['levels']['2']['firstEventLatency']['meanMs']}")
        for index in range(1, rounds + 1):
            record = execute_sse_round(spec, ctx)
            record["round"] = index
            scenario["rounds"].append(record)
            level_summary = {
                level: {
                    "successful": value["successfulStreams"],
                    "failed": value["failedStreams"],
                    "firstMeanMs": value["firstEventLatency"]["meanMs"],
                    "firstMaxMs": value["firstEventLatency"]["maxMs"],
                    "intervalMeanMs": value["eventInterval"]["meanMs"],
                    "activeObserved": value["activeStreamsObserved"],
                    "activeAfter": value["activeStreamsAfter"],
                    "released": value["activeStreamsReleased"],
                    "memoryDelta": value["gatewayMemory"]["deltaActiveBytes"],
                }
                for level, value in record["levels"].items()
            }
            out(f"[bench] {name} round={index} valid={record['valid']} "
                f"levels={json.dumps(level_summary, ensure_ascii=False)}")
        scenario["median"] = median_sse_rounds(scenario["rounds"], list(spec["levels"]))
    elif spec["kind"] == "hot":
        if warmup > 0:
            warm = execute_http_round(name, spec, ctx, warmup)
            scenario["warmup"] = {
                "throughputRps": warm["throughputRps"],
                "completedRequests": warm["completedRequests"],
                "clientCpuCores": warm["clientCpuCores"],
            }
            out(f"[bench] {name} warmup rps={warm['throughputRps']} "
                f"clientCpu={warm['clientCpuCores']}")
        for index in range(1, rounds + 1):
            record = execute_hot_round(index, spec, ctx, duration)
            record["round"] = index
            scenario["rounds"].append(record)
            out(f"[bench] {name} round={index} rps={record['throughputRps']} "
                f"p95={record['latency']['p95Ms']} max={record['latency']['maxMs']} "
                f"statuses={record['statusCounts']} publishApplyMs={record['publish'].get('applyMs')} "
                f"windowMaxMs={record['publishWindow']['latency']['maxMs']} valid={record['valid']}")
        scenario["median"] = median_http_rounds(scenario["rounds"])
    else:
        raise DrillError(f"unknown benchmark scenario kind: {spec['kind']}")
    return scenario


def run_bench(
    env_file: Path,
    secrets_file: Path,
    runtime_dir: Path,
    project: str,
    rounds: int,
    duration: float,
    warmup: float,
    scenarios: str = "",
) -> int:
    started_at = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    result: Dict[str, Any] = {
        "schemaVersion": 1,
        "startedAt": started_at,
        "project": project,
        "environment": {},
        "scenarios": {},
        "notes": [],
    }
    bench_published = False
    try:
        if rounds < 1:
            raise DrillError("rounds must be at least 1")
        if duration <= 0:
            raise DrillError("duration must be positive")
        ctx = bench_context(project, env_file, secrets_file, runtime_dir)
        os.environ["__ARGUSGATE_BENCH_KEY"] = ctx["key_a"]
        result["environment"] = collect_environment(project, ctx, rounds, duration, warmup)
        selected_names = [part.strip() for part in scenarios.split(",") if part.strip()]
        specs = scenario_specs(ctx["key_a"])
        if selected_names:
            unknown = [name for name in selected_names if name not in specs]
            if unknown:
                raise DrillError("unknown benchmark scenario(s): " + ",".join(unknown))
        else:
            selected_names = list(specs.keys())

        # Publish a benchmark-only quota limit through the public center API.
        publish_started = time.perf_counter()
        bench_pub = publish_timed(
            ctx["center"], ctx["bench_config"], "014B benchmark setup",
            f"bench-setup-{int(time.time() * 1000)}")
        bench_published = True
        result["setupPublish"] = {**bench_pub, "totalMs": round((time.perf_counter() - publish_started) * 1000.0, 1)}
        out(f"[bench] benchmark config applied sha={bench_pub['shaPrefix']} "
            f"applyMs={bench_pub['applyMs']}")

        for name in selected_names:
            scenario = run_scenario(name, specs[name], ctx, rounds, duration, warmup)
            result["scenarios"][name] = scenario
            # Persist incrementally so a long run keeps completed raw aggregates.
            write_json(evidence_dir(runtime_dir) / "benchmark-results.json", result)
        out("[bench] all scenarios completed")
        return 0
    except Exception as exc:  # noqa: BLE001
        result["error"] = truncate(str(exc), 500)
        out(f"[bench] FAILED: {type(exc).__name__}: {truncate(str(exc), 500)}")
        return 1
    finally:
        os.environ.pop("__ARGUSGATE_BENCH_KEY", None)
        try:
            if "ctx" in locals():
                fake_reset("primary", "all")
                fake_reset("fallback", "all")
                if bench_published:
                    restore = publish_timed(
                        ctx["center"], ctx["base_config"], "014B restore base config",
                        f"bench-restore-{int(time.time() * 1000)}")
                    result["restorePublish"] = restore
                    out(f"[bench] restored base config sha={restore['shaPrefix']}")
        except Exception as exc:  # noqa: BLE001
            result.setdefault("notes", []).append(
                f"cleanup error: {type(exc).__name__}: {truncate(str(exc), 200)}")
        result["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
        try:
            write_json(evidence_dir(runtime_dir) / "benchmark-results.json", result)
        except Exception:  # noqa: BLE001
            pass
