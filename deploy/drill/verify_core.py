#!/usr/bin/env python3
"""014A real-component drill scenarios (stdlib only, isolated argusgate-drill project)."""
from __future__ import annotations

import concurrent.futures
import http.client
import json
import os
import re
import socket
import sys
import threading
import time
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

sys.path.insert(0, str(Path(__file__).resolve().parent))

from drill_lib import (  # noqa: E402
    ALL_SERVICES,
    CENTER_URL,
    DEMO_A_URL,
    DEMO_B_URL,
    FAKE_FALLBACK_URL,
    FAKE_PRIMARY_URL,
    GATEWAY_URL,
    MANAGEMENT_URL,
    NACOS_CONSOLE_URL,
    PROMETHEUS_URL,
    CenterClient,
    DrillError,
    center_publish_config,
    center_wait_settled,
    compose,
    container_id,
    container_status,
    docker,
    evidence_dir,
    find_components,
    gateway_health,
    gateway_metrics_text,
    gateway_snapshot,
    http_json,
    load_secrets,
    prometheus_query,
    published_ports,
    readiness_components,
    read_env_file,
    redact,
    request,
    service_health_detail,
    sha256_hex,
    truncate,
    wait_dependencies_ready,
    wait_gateway_ready,
    wait_service,
    wait_until,
    write_json,
)
from nacos_tool import NacosClient  # noqa: E402


def out(message: str) -> None:
    print(message, flush=True)


class Recorder:
    def __init__(self, path: Path) -> None:
        self.path = path
        self.results: List[Dict[str, Any]] = []
        self.started = time.strftime("%Y-%m-%dT%H:%M:%S%z")

    def check(
        self,
        group: str,
        name: str,
        description: str,
        condition: bool,
        actual: Any,
        expected: Any = None,
    ) -> bool:
        item = {
            "group": group,
            "check": name,
            "description": description,
            "expected": expected,
            "actual": actual,
            "passed": bool(condition),
            "occurredAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        }
        self.results.append(item)
        mark = "PASS" if condition else "FAIL"
        out(f"[{mark}] {group}.{name} {description}")
        self.flush()
        return bool(condition)

    def record(self, group: str, name: str, description: str, actual: Any) -> None:
        self.check(group, name, description, True, actual, "record only")

    def fail(self, group: str, name: str, exc: BaseException) -> None:
        self.check(group, name, f"unexpected error: {type(exc).__name__}: {redact(str(exc))}", False,
                   {"error": type(exc).__name__}, "no exception")

    def flush(self) -> None:
        failed = [r for r in self.results if not r["passed"]]
        write_json(
            self.path,
            {
                "startedAt": self.started,
                "updatedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
                "total": len(self.results),
                "failed": len(failed),
                "results": self.results,
            },
        )


def access_logs(project: str, since_epoch: float) -> List[Dict[str, str]]:
    cid = container_id(project, "gateway-core", include_stopped=True)
    if not cid:
        return []
    completed = docker(
        ["logs", "--since", str(max(0, int(since_epoch) - 1)), cid],
        timeout=30,
        check=False,
    )
    logs: List[Dict[str, str]] = []
    for line in completed.splitlines():
        marker = " access traceId="
        idx = line.find(marker)
        if idx < 0:
            continue
        body = "traceId=" + line[idx + len(marker):]
        fields: Dict[str, str] = {}
        for key, value in re.findall(r"([A-Za-z0-9_]+)=([^\s]*)", body):
            fields[key] = value.strip()
        if fields.get("traceId"):
            logs.append(fields)
    return logs


def gateway_logs_since(project: str, since_epoch: float) -> str:
    cid = container_id(project, "gateway-core", include_stopped=True)
    if not cid:
        return ""
    return docker(
        ["logs", "--since", str(max(0, int(since_epoch) - 1)), cid],
        timeout=30,
        check=False,
    )


def find_access_log(project: str, since_epoch: float, trace_id: Optional[str]) -> Optional[Dict[str, str]]:
    if not trace_id:
        return None
    matches = [row for row in access_logs(project, since_epoch) if row.get("traceId") == trace_id]
    return matches[-1] if matches else None


def wait_access_log(project: str, since_epoch: float, trace_id: Optional[str], timeout: float = 8.0) -> Optional[Dict[str, str]]:
    if not trace_id:
        return None
    try:
        return wait_until(
            f"access log for traceId={trace_id}",
            lambda: find_access_log(project, since_epoch, trace_id),
            timeout=timeout,
            interval=0.2,
        )
    except DrillError:
        return None


def expect_log(
    rec: Recorder,
    group: str,
    name: str,
    description: str,
    project: str,
    started: float,
    trace_id: Optional[str],
    expected_fields: Dict[str, str],
    timeout: float = 8.0,
    quota_result_allowed: Optional[Tuple[str, ...]] = None,
) -> Dict[str, str]:
    log = wait_access_log(project, started, trace_id, timeout=timeout) or {}
    actual = {key: log.get(key) for key in expected_fields}
    compare_fields = {
        key: value for key, value in expected_fields.items()
        if not (key == "quotaResult" and quota_result_allowed is not None)
    }
    passed = bool(log) and all(str(log.get(key)) == str(value) for key, value in compare_fields.items())
    expected_record: Dict[str, Any] = dict(expected_fields)
    if quota_result_allowed is not None:
        passed = passed and log.get("quotaResult") in quota_result_allowed
        expected_record["quotaResultAllowed"] = list(quota_result_allowed)
    record = {"logFound": bool(log), "traceId": trace_id, "fields": actual}
    rec.check(group, name, description, passed, record, expected_record)
    return log


def gateway_call(
    method: str,
    path: str,
    key: Optional[str] = None,
    payload: Any = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = 15.0,
    raw_body: Optional[bytes] = None,
) -> Dict[str, Any]:
    merged = dict(headers or {})
    if key:
        merged["X-API-Key"] = key
    body = raw_body
    if payload is not None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        merged.setdefault("Content-Type", "application/json")
    return request(method, GATEWAY_URL + path, merged, body, timeout=timeout)


def trace_of(response: Dict[str, Any]) -> Optional[str]:
    value = (response.get("headers") or {}).get("x-trace-id")
    if value:
        return value
    parsed = response.get("json")
    if isinstance(parsed, dict) and parsed.get("traceId"):
        return str(parsed["traceId"])
    return None


def error_code(response: Dict[str, Any]) -> Optional[str]:
    parsed = response.get("json")
    if isinstance(parsed, dict):
        return parsed.get("code")
    return None


def metric_lines(text: str) -> List[Tuple[str, Dict[str, str], float]]:
    parsed: List[Tuple[str, Dict[str, str], float]] = []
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
            value = float(value_text)
        except ValueError:
            continue
        parsed.append((name, labels, value))
    return parsed


def metric_value(text: str, name: str, labels: Optional[Dict[str, str]] = None) -> float:
    labels = labels or {}
    total = 0.0
    for metric_name, metric_labels, value in metric_lines(text):
        if metric_name != name:
            continue
        if all(metric_labels.get(key) == expected for key, expected in labels.items()):
            total += value
    return total


def metric_matching(text: str, name: str, contains: Optional[str] = None) -> List[Dict[str, Any]]:
    rows: List[Dict[str, Any]] = []
    for metric_name, labels, value in metric_lines(text):
        if metric_name != name:
            continue
        line = metric_name + "{" + ",".join(f'{k}="{v}"' for k, v in sorted(labels.items())) + "}"
        if contains and contains not in line:
            continue
        rows.append({"line": line, "labels": labels, "value": value})
    return rows


def fake_url(name: str) -> str:
    return FAKE_PRIMARY_URL if name == "primary" else FAKE_FALLBACK_URL


def fake_state(name: str, **fields: Any) -> Dict[str, Any]:
    form: Dict[str, str] = {}
    for key, value in fields.items():
        if isinstance(value, bool):
            form[key] = "true" if value else "false"
        else:
            form[key] = str(value)
    body = urllib.parse.urlencode(form).encode("utf-8")
    response = request(
        "POST",
        fake_url(name) + "/_drill/state",
        {"Content-Type": "application/x-www-form-urlencoded"},
        body,
        timeout=5.0,
    )
    if response["status"] != 200:
        raise DrillError(f"fake {name} state update failed status={response['status']}")
    return response["json"] or {}


def fake_get_state(name: str) -> Dict[str, Any]:
    response = request("GET", fake_url(name) + "/_drill/state", timeout=5.0)
    if response["status"] != 200 or not isinstance(response["json"], dict):
        raise DrillError(f"fake {name} state read failed status={response['status']}")
    return response["json"]


def fake_reset(name: str, mode: str = "all") -> None:
    response = request(
        "POST",
        fake_url(name) + "/_drill/reset",
        {"Content-Type": "text/plain"},
        ("all" if mode == "all" else "stats").encode("utf-8"),
        timeout=5.0,
    )
    if response["status"] != 200:
        raise DrillError(f"fake {name} reset failed status={response['status']}")


def fake_stats(name: str) -> Dict[str, Any]:
    response = request("GET", fake_url(name) + "/_drill/stats", timeout=5.0)
    if response["status"] != 200 or not isinstance(response["json"], dict):
        raise DrillError(f"fake {name} stats read failed status={response['status']}")
    return response["json"]


def model_stats(stats: Dict[str, Any], model: str) -> Dict[str, int]:
    entry = (stats.get("models") or {}).get(model) or {}
    keys = (
        "requests", "completed", "first_event_written", "first_byte_written",
        "dropped_before_first_event", "disconnected_after_events", "failed_status", "cancelled",
    )
    return {key: int(entry.get(key, 0)) for key in keys}


class SseConnection:
    def __init__(self, connection: http.client.HTTPConnection, response: http.client.HTTPResponse,
                 started: float, status: int, headers: Dict[str, str]) -> None:
        self.connection = connection
        self.response = response
        self.started = started
        self.status = status
        self.headers = headers
        self._lines: List[str] = []
        self.body_text: Optional[str] = None
        self.closed = False

    def next_event(self) -> Optional[Dict[str, Any]]:
        while True:
            line = self.response.readline()
            now = time.perf_counter()
            if not line:
                if self._lines:
                    return self._flush_event(now)
                return None
            text = line.decode("utf-8", "replace").rstrip("\r\n")
            if text == "":
                if self._lines:
                    return self._flush_event(now)
                continue
            self._lines.append(text)

    def _flush_event(self, now: float) -> Dict[str, Any]:
        raw_lines = self._lines
        self._lines = []
        data_lines = [line[5:].lstrip() for line in raw_lines if line.startswith("data:")]
        comment_lines = [line for line in raw_lines if line.startswith(":")]
        event: Dict[str, Any] = {
            "t_ms": round((now - self.started) * 1000.0, 1),
            "type": "other",
            "raw": redact("\n".join(raw_lines))[:500],
        }
        if comment_lines and not data_lines:
            event["type"] = "heartbeat"
            return event
        if data_lines:
            data = "\n".join(data_lines)
            if data.strip() == "[DONE]":
                event["type"] = "done"
                return event
            try:
                payload = json.loads(data)
            except Exception:
                event["type"] = "invalid_json"
                return event
            if isinstance(payload, dict):
                if payload.get("usage") is not None and not payload.get("choices"):
                    event["type"] = "usage"
                    event["usage"] = payload.get("usage")
                elif payload.get("choices"):
                    event["type"] = "content"
                    event["model"] = payload.get("model")
                else:
                    event["type"] = "sse_json"
        return event

    def read_all(self, limit: int = 500, timeout: float = 20.0) -> List[Dict[str, Any]]:
        events: List[Dict[str, Any]] = []
        deadline = time.monotonic() + timeout
        try:
            while len(events) < limit and time.monotonic() < deadline:
                event = self.next_event()
                if event is None:
                    break
                events.append(event)
                if event["type"] == "done":
                    break
        except (socket.timeout, TimeoutError, OSError, http.client.HTTPException) as exc:
            events.append({"type": "read_error", "error": type(exc).__name__,
                           "t_ms": round((time.perf_counter() - self.started) * 1000.0, 1)})
        return events

    def elapsed_ms(self) -> float:
        return round((time.perf_counter() - self.started) * 1000.0, 1)

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        raw_socket = getattr(self.connection, "sock", None)
        if raw_socket is not None:
            try:
                raw_socket.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
        try:
            self.response.close()
        except Exception:
            pass
        try:
            self.connection.close()
        except Exception:
            pass


def open_sse(payload: Dict[str, Any], key: str, timeout: float = 20.0) -> SseConnection:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    connection = http.client.HTTPConnection("127.0.0.1", 8080, timeout=timeout)
    started = time.perf_counter()
    connection.request(
        "POST",
        "/v1/chat/completions",
        body=body,
        headers={
            "Content-Type": "application/json",
            "Accept": "text/event-stream",
            "X-API-Key": key,
        },
    )
    response = connection.getresponse()
    headers = {name.lower(): value for name, value in response.getheaders()}
    sse = SseConnection(connection, response, started, response.status, headers)
    if response.status != 200:
        try:
            sse.body_text = response.read(65536).decode("utf-8", "replace")
        except Exception:
            sse.body_text = None
    return sse


def parallel_gateway_calls(specs: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    barrier = threading.Barrier(len(specs))
    results: List[Optional[Dict[str, Any]]] = [None] * len(specs)

    def run(index: int, spec: Dict[str, Any]) -> None:
        try:
            barrier.wait(timeout=5)
        except Exception:
            pass
        results[index] = gateway_call(**spec)

    with concurrent.futures.ThreadPoolExecutor(max_workers=len(specs)) as pool:
        futures = [pool.submit(run, index, spec) for index, spec in enumerate(specs)]
        for future in futures:
            future.result()
    return [item or {"status": None, "error": "no_result"} for item in results]


class VerifyContext:
    def __init__(self, project: str, env_path: Path, secrets_path: Path, runtime_dir: Path,
                 recorder: Recorder) -> None:
        self.project = project
        self.env_path = env_path
        self.secrets_path = secrets_path
        self.runtime_dir = runtime_dir
        self.logs_dir = runtime_dir / "logs"
        self.evidence_dir = evidence_dir(runtime_dir)
        self.rec = recorder
        self.env = read_env_file(env_path)
        self.secrets = load_secrets(secrets_path)
        self.namespace = self.env.get("NACOS_NAMESPACE", "public")
        self.log_path = self.logs_dir / "verify-compose.log"
        self.center = CenterClient(self.secrets["admin_token"], timeout=15.0)
        self.nacos = NacosClient(NACOS_CONSOLE_URL, self.env["NACOS_USERNAME"], self.env["NACOS_PASSWORD"])
        self.prepare = json.loads((self.evidence_dir / "prepare.json").read_text(encoding="utf-8"))
        initial = self.prepare.get("steps", {}).get("initialPublish", {}).get("center", {})
        self.base_version_id = initial.get("versionId")
        if not self.base_version_id:
            raise DrillError("prepare evidence does not contain initial center versionId")
        self.base_text, self.base_sha, self.base_config = self.read_content(self.base_version_id)
        self.base_prefix = self.base_sha[:12]

    def compose(self, args: List[str], timeout: float = 120.0, check: bool = True) -> str:
        completed = compose(self.project, self.env_path, args, timeout=timeout,
                            log_path=self.log_path, check=check)
        return completed.stdout

    def stop_service(self, service: str, timeout: float = 90.0) -> None:
        self.compose(["stop", service], timeout=timeout)

    def start_service(self, service: str, wait_health: bool = True, timeout: float = 180.0) -> None:
        self.compose(["start", service], timeout=60)
        if wait_health:
            wait_service(self.project, service, timeout=timeout)

    def recreate_gateway(self) -> None:
        self.compose(["up", "-d", "--no-deps", "--force-recreate", "gateway-core"], timeout=180)
        wait_service(self.project, "gateway-core", timeout=180)
        wait_gateway_ready(timeout=120)
        wait_dependencies_ready(timeout=60)

    def read_content(self, version_id: str) -> Tuple[str, str, Dict[str, Any]]:
        response = self.center.version_content(version_id)
        if response["status"] != 200:
            raise DrillError(f"center content read failed status={response['status']}")
        text = response["text"]
        try:
            parsed = json.loads(text)
        except Exception as exc:
            raise DrillError(f"center content is not JSON: {type(exc).__name__}") from exc
        return text, sha256_hex(text), parsed

    def publish_config(self, config: Dict[str, Any], reason: str, key: Optional[str] = None,
                       timeout: float = 60.0) -> Dict[str, Any]:
        t0 = time.perf_counter()
        result = center_publish_config(
            self.center, config, reason,
            key or f"verify-{int(time.time() * 1000)}-{len(self.rec.results)}",
            timeout=timeout,
        )
        version_id = result["versionId"]
        text, sha, parsed = self.read_content(version_id)
        wait_gateway_revision(self, sha[:12], timeout=30)
        snapshot = gateway_snapshot()
        result.update({
            "content": parsed,
            "text": text,
            "sha256": sha,
            "applyLatencyMs": round((time.perf_counter() - t0) * 1000.0, 1),
            "gatewayConfigVersion": snapshot.get("configVersion"),
            "gatewaySourceRevision": snapshot.get("sourceRevision"),
        })
        return result

    def rollback_to(self, target_version_id: str, reason: str) -> Dict[str, Any]:
        view = self.center.publication()
        response = self.center.rollback(
            target_version_id, int(view["stateRevision"]), reason,
            f"verify-rollback-{int(time.time() * 1000)}-{len(self.rec.results)}",
        )
        if response["status"] != 202:
            raise DrillError(f"rollback request failed status={response['status']} body={truncate(redact(response['text']), 500)}")
        settled = center_wait_settled(self.center, timeout=60)
        task = settled.get("task") or {}
        confirmed = (settled.get("confirmedVersion") or {}).get("versionId")
        if task.get("status") != "PUBLISHED" or not confirmed:
            raise DrillError(f"rollback did not finish task={task.get('status')} error={task.get('lastErrorCode')}")
        text, sha, parsed = self.read_content(confirmed)
        wait_gateway_revision(self, sha[:12], timeout=30)
        snapshot = gateway_snapshot()
        detail_view = self.center.version_detail(confirmed)
        return {
            "versionId": confirmed,
            "sourceVersionId": detail_view.get("sourceVersionId"),
            "sha256": sha,
            "text": text,
            "config": parsed,
            "gatewayConfigVersion": snapshot.get("configVersion"),
            "gatewaySourceRevision": snapshot.get("sourceRevision"),
        }

    def confirmed_id(self) -> str:
        view = self.center.publication()
        confirmed = view.get("confirmedVersion") or {}
        version_id = confirmed.get("versionId")
        if not version_id:
            raise DrillError("center has no confirmed version")
        return version_id

    def ensure_base(self) -> None:
        confirmed = self.confirmed_id()
        text, sha, _ = self.read_content(confirmed)
        if sha != self.base_sha:
            self.rollback_to(self.base_version_id, "014A ensure base configuration before/after scenario")
        wait_gateway_revision(self, self.base_prefix, timeout=30)

    def wait_nacos_instances(self, service: str, predicate, description: str, timeout: float = 60.0) -> List[Dict[str, Any]]:
        wait_until(
            description,
            lambda: bool(predicate(self.nacos.list_instances(service, "DEFAULT_GROUP", self.namespace))),
            timeout=timeout,
            interval=0.5,
        )
        return self.nacos.list_instances(service, "DEFAULT_GROUP", self.namespace)

    def wait_service_instance_gauge(self, service: str, expected: int, timeout: float = 60.0) -> float:
        wait_until(
            f"gateway service instance gauge {service}={expected}",
            lambda: int(round(metric_value(gateway_metrics_text(), "argusgate_service_instances",
                                           {"service": service, "state": "available"}))) == expected,
            timeout=timeout,
            interval=0.5,
        )
        return metric_value(gateway_metrics_text(), "argusgate_service_instances",
                            {"service": service, "state": "available"})

    def wait_service_instance_gauge_optional(self, service: str, expected: int,
                                             timeout: float = 20.0) -> float:
        deadline = time.monotonic() + timeout
        value = 0.0
        while True:
            value = metric_value(gateway_metrics_text(), "argusgate_service_instances",
                                 {"service": service, "state": "available"})
            if int(round(value)) == expected or time.monotonic() >= deadline:
                return value
            time.sleep(0.5)

    def wait_redis_dependency(self, state_ok, timeout: float = 45.0) -> Dict[str, Any]:
        def probe() -> Optional[Dict[str, Any]]:
            components = readiness_components()
            for component in components:
                if "redis" in str(component.get("dependency", "")).lower():
                    if state_ok(str(component.get("state", "")).lower()):
                        return component
            return None

        return wait_until("gateway readiness redis component state", probe, timeout=timeout, interval=0.5)

    def wait_redis_recovery(self, api_key: str, timeout: float = 45.0) -> Dict[str, Any]:
        """Redis dependency state changes only when the gateway touches Redis, so probe with traffic."""
        deadline = time.monotonic() + timeout
        last: Dict[str, Any] = {}
        while time.monotonic() < deadline:
            for component in readiness_components():
                if "redis" in str(component.get("dependency", "")).lower():
                    last = component
                    if str(component.get("state", "")).lower() == "up":
                        return component
            gateway_call("GET", "/api/rate-key/echo?case=redis-recovery-probe", api_key, timeout=10)
            time.sleep(0.3)
        raise DrillError(f"timeout waiting redis dependency recovery; last={last}")

    def wait_nacos_dependency(self, state_ok, timeout: float = 45.0) -> List[Dict[str, Any]]:
        def probe() -> Optional[List[Dict[str, Any]]]:
            components = readiness_components()
            matched = [c for c in components if "nacos" in str(c.get("dependency", "")).lower()]
            if matched and all(state_ok(str(c.get("state", "")).lower()) for c in matched):
                return matched
            return None

        return wait_until("gateway readiness nacos components state", probe, timeout=timeout, interval=0.5)


def wait_gateway_revision(ctx: VerifyContext, prefix: str, timeout: float = 30.0) -> Dict[str, Any]:
    def probe() -> Optional[Dict[str, Any]]:
        snapshot = gateway_snapshot()
        if snapshot.get("sourceRevision") == prefix:
            return snapshot
        return None

    return wait_until(f"gateway snapshot sourceRevision={prefix}", probe, timeout=timeout, interval=0.3)


def wait_nacos_content(nacos: NacosClient, namespace: str, expected: str, timeout: float = 30.0) -> None:
    wait_until(
        "Nacos config content readback",
        lambda: nacos.read_config("argusgate-gateway.json", "ARGUSGATE", namespace) == expected,
        timeout=timeout,
        interval=0.3,
    )


def set_env_value(path: Path, key: str, value: str) -> None:
    mode = path.stat().st_mode & 0o777
    lines = path.read_text(encoding="utf-8").splitlines()
    replaced = False
    output: List[str] = []
    for line in lines:
        if line.startswith(key + "="):
            output.append(f"{key}={value}")
            replaced = True
        else:
            output.append(line)
    if not replaced:
        output.append(f"{key}={value}")
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text("\n".join(output) + "\n", encoding="utf-8")
    tmp.chmod(mode)
    os.replace(tmp, path)
    path.chmod(mode)


def flush_redis(ctx: VerifyContext) -> None:
    cmd = ["exec", container_id(ctx.project, "redis") or "argusgate-drill-redis-1",
           "sh", "-c", 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli FLUSHALL']
    run = docker(cmd, timeout=15, check=False)
    if "OK" not in run and "error" in run.lower():
        raise DrillError("drill Redis FLUSHALL failed")


def clone_config(config: Dict[str, Any]) -> Dict[str, Any]:
    return json.loads(json.dumps(config))


def route_in(config: Dict[str, Any], route_id: str) -> Dict[str, Any]:
    for route in config.get("routes", []):
        if route.get("route-id") == route_id:
            return route
    raise DrillError(f"route not found in config: {route_id}")


def add_hot_route(config: Dict[str, Any]) -> Dict[str, Any]:
    updated = clone_config(config)
    if not any(route.get("route-id") == "http-hot" for route in updated["routes"]):
        updated["routes"].append({
            "route-id": "http-hot",
            "path-pattern": "/api/hot/**",
            "methods": ["GET"],
            "upstream-uri": "lb://demo-provider",
            "strip-prefix": 2,
            "auth-policy": "API_KEY",
        })
    for key in updated["api-keys"]:
        if key["key-id"] == "drill-alpha-0003" and "http-hot" not in key["allowed-routes"]:
            key["allowed-routes"].append("http-hot")
    return updated


def chat_payload(max_tokens: int = 16, stream: bool = False, extra: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    payload: Dict[str, Any] = {
        "model": "chat-default",
        "messages": [{"role": "user", "content": "014A drill"}],
        "max_completion_tokens": max_tokens,
    }
    if stream:
        payload["stream"] = True
    if extra:
        payload.update(extra)
    return payload


# ---------------------------------------------------------------------------
# 8.1 startup and SDK registration


def group_startup(ctx: VerifyContext) -> None:
    group = "startup"
    rec = ctx.rec
    try:
        details = [service_health_detail(ctx.project, service) for service in ALL_SERVICES]
        healthy = all(
            item["state"] == "running" and item["health"] in ("healthy", "running")
            for item in details
        )
        rec.check(group, "all_services", "compose 全部服务健康且运行", healthy, details,
                  "all running and healthy")

        ports = published_ports(ctx.project)
        bad_bindings: List[str] = []
        postgres_binding = None
        for entry in ports:
            for binding in entry["ports"].split(","):
                binding = binding.strip()
                if "->" in binding and not binding.startswith("127.0.0.1:"):
                    bad_bindings.append(entry["name"] + ":" + binding)
            if "postgres" in entry["name"].lower():
                postgres_binding = entry["ports"]
        rec.check(group, "ports_loopback", "所有发布端口仅绑定 127.0.0.1",
                  not bad_bindings, {"published": ports, "bad": bad_bindings}, "no non-loopback bindings")
        rec.check(group, "postgres_no_port", "PostgreSQL 未发布宿主机端口",
                  postgres_binding is not None and "->" not in postgres_binding,
                  postgres_binding, "no published port")

        health = gateway_health()
        components = find_components(health.get("json") or {}) or []
        rec.check(group, "gateway_readiness", "网关 readiness UP 且依赖组件均为 up/disabled",
                  health["status"] == 200 and (health.get("json") or {}).get("status") == "UP"
                  and bool(components) and all(c.get("state") in ("up", "disabled") for c in components),
                  {"http": health["status"], "status": (health.get("json") or {}).get("status"),
                   "components": components}, "HTTP 200 UP")

        snapshot = gateway_snapshot()
        rec.check(group, "config_snapshot", "配置快照 sourceRevision 与中心 confirm 内容摘要一致",
                  snapshot.get("sourceRevision") == ctx.base_prefix,
                  {"configVersion": snapshot.get("configVersion"),
                   "sourceRevision": snapshot.get("sourceRevision"),
                   "routeCount": snapshot.get("routeCount"),
                   "apiKeyCount": snapshot.get("apiKeyCount")},
                  {"sourceRevision": ctx.base_prefix})

        expected_meta = {
            "demo-provider": {("v1", "8082", 5.0), ("v2", "8082", 1.0)},
            "demo-dubbo-provider": {("v1", "20880", 5.0), ("v2", "20880", 1.0)},
        }
        summary: Dict[str, Any] = {}
        ok = True
        for service, wanted in expected_meta.items():
            declared = ctx.nacos.list_instances(service, "DEFAULT_GROUP", ctx.namespace)
            actual_set = set()
            safe_instances = []
            for inst in declared:
                meta = inst.get("metadata") or {}
                row = {
                    "ip": inst.get("ip"), "port": inst.get("port"),
                    "weight": inst.get("weight"), "healthy": inst.get("healthy"),
                    "enabled": inst.get("enabled"),
                    "metadata": {k: meta.get(k) for k in
                                 ("scheme", "argusgate.sdk.version", "argusgate.service.version")},
                }
                safe_instances.append(row)
                scheme = meta.get("scheme")
                version = str(meta.get("argusgate.service.version", ""))
                if (inst.get("healthy") is True and inst.get("enabled") is True
                        and meta.get("argusgate.sdk.version") == "1"
                        and ((service == "demo-provider" and scheme == "http")
                             or (service == "demo-dubbo-provider" and scheme == "dubbo"))):
                    actual_set.add((version, str(inst.get("port")), round(float(inst.get("weight", 0)), 2)))
            summary[service] = {"instances": safe_instances, "complete": actual_set == wanted}
            ok = ok and actual_set == wanted
        rec.check(group, "sdk_registration", "Nacos 中实例服务、分组、权重、协议和版本元数据正确",
                  ok, summary, {k: sorted(list(v)) for k, v in expected_meta.items()})

        # Stop demo B, observe deregistration, restore and verify re-registration.
        ctx.stop_service("demo-provider-b")
        after_stop = ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: sorted(str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items) == ["v1"],
            "demo-provider-v2 deregistration after stop", timeout=45,
        )
        rec.check(group, "sdk_deregister", "停止 demo B 后 Nacos 仅保留 v1 实例",
                  len(after_stop) == 1,
                  [{"version": (i.get("metadata") or {}).get("argusgate.service.version"),
                    "port": i.get("port"), "healthy": i.get("healthy")} for i in after_stop], "1 instance v1")
        gateway_call("GET", "/api/http/echo?probe=after-stop", ctx.secrets["api_key_a"], timeout=10)
        ctx.start_service("demo-provider-b")
        after_start = ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-provider re-registration after start", timeout=60,
        )
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)
        probe = gateway_call("GET", "/api/http/echo?probe=after-restart", ctx.secrets["api_key_a"], timeout=10)
        rec.check(group, "sdk_reregister", "恢复 demo B 后重新注册且网关流量正常",
                  len(after_start) == 2 and probe["status"] == 200,
                  {"instances": len(after_start), "probeStatus": probe["status"]}, "2 instances and HTTP 200")

        started = time.time()
        probe2 = gateway_call("GET", "/api/http/echo?probe=log", ctx.secrets["api_key_a"], timeout=10)
        expect_log(rec, group, "access_log_config_version",
                   "访问日志 configVersion 与快照一致", ctx.project, started, trace_of(probe2),
                   {"status": "200", "routeId": "http-basic", "configVersion": str(snapshot.get("configVersion"))})

        result = prometheus_query('up{job="argusgate"}')
        rec.check(group, "prometheus_target", "Prometheus 抓取 gateway-core 正常",
                  result and result[0].get("value", [None, "0"])[1] == "1",
                  result[0].get("value") if result else None, "up == 1")
    except Exception as exc:
        rec.fail(group, "startup_error", exc)
        try:
            ctx.start_service("demo-provider-b", wait_health=True)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.2 HTTP and Dubbo


def group_http_dubbo(ctx: VerifyContext) -> None:
    group = "http_dubbo"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    key_b = ctx.secrets["api_key_b"]
    try:
        started = time.time()
        response = gateway_call("GET", "/api/http/echo?case=basic", key_a, timeout=10)
        body = response["json"] if isinstance(response["json"], dict) else {}
        text = response["text"]
        rec.check(group, "http_echo", "HTTP echo 正常转发，身份头正确且原始 API Key 不到达下游",
                  response["status"] == 200 and body.get("apiKeyId") == "drill-alpha-0003"
                  and body.get("owner") == "owner-a" and key_a not in text,
                  {"status": response["status"], "apiKeyId": body.get("apiKeyId"),
                   "owner": body.get("owner"), "keyLeaked": key_a in text},
                  "200, identity forwarded, no raw key")
        expect_log(rec, group, "http_echo_log", "HTTP 转发访问日志字段完整", ctx.project, started,
                   trace_of(response),
                   {"status": "200", "routeId": "http-basic", "upstreamAttempts": "1",
                    "errorCode": "-", "authFailure": "-", "apiKeyId": "drill-alpha-0003"})

        started = time.time()
        echo = gateway_call("POST", "/api/dubbo/echo", key_a, payload=["hello-014"], timeout=10)
        rec.check(group, "dubbo_echo", "Dubbo echo 泛化调用成功并按 API Key 分桶到 v2 候选",
                  echo["status"] == 200 and echo["text"].strip() == '"echo:hello-014"',
                  {"status": echo["status"], "body": truncate(echo["text"], 200)}, '200 "echo:hello-014"')
        expect_log(rec, group, "dubbo_echo_log", "Dubbo echo 日志记录灰度候选与版本", ctx.project, started,
                   trace_of(echo),
                   {"status": "200", "routeId": "demo-dubbo-echo", "grayCohort": "candidate",
                    "grayVersion": "v2", "grayFallback": "false"})

        started = time.time()
        add = gateway_call("POST", "/api/dubbo/add", key_a, payload=[2, 3], timeout=10)
        bad_type = gateway_call("POST", "/api/dubbo/add", key_a, payload=["2", 3], timeout=10)
        rec.check(group, "dubbo_add", "Dubbo add 泛化调用成功且参数类型转换严格",
                  add["status"] == 200 and add["text"].strip() == "5"
                  and bad_type["status"] == 400 and error_code(bad_type) == "BAD_REQUEST",
                  {"okStatus": add["status"], "okBody": add["text"].strip(),
                   "badStatus": bad_type["status"], "badCode": error_code(bad_type)},
                  {"add": 5, "badType": "400 BAD_REQUEST"})
        expect_log(rec, group, "dubbo_add_log", "Dubbo add 访问日志记录正常尝试",
                   ctx.project, started - 2, trace_of(add),
                   {"status": "200", "routeId": "demo-dubbo-add", "upstreamAttempts": "1"})

        started = time.time()
        failed = gateway_call("POST", "/api/dubbo/fail", key_a, timeout=10)
        rec.check(group, "dubbo_fail", "Dubbo fail 返回统一安全错误",
                  failed["status"] == 502 and error_code(failed) == "BAD_GATEWAY"
                  and "IllegalStateException" not in failed["text"],
                  {"status": failed["status"], "code": error_code(failed),
                   "body": truncate(redact(failed["text"]), 200)}, "502 BAD_GATEWAY without internal detail")
        expect_log(rec, group, "dubbo_fail_log", "Dubbo fail 日志 errorCode 与尝试次数",
                   ctx.project, started, trace_of(failed),
                   {"status": "502", "routeId": "demo-dubbo-fail", "errorCode": "BAD_GATEWAY",
                    "upstreamAttempts": "1"})

        started = time.time()
        delay = gateway_call("POST", "/api/dubbo/delay", key_a, payload=[500], timeout=10)
        rec.check(group, "dubbo_delay", "Dubbo delay 超时返回 504 且非幂等不重试",
                  delay["status"] == 504 and error_code(delay) == "GATEWAY_TIMEOUT",
                  {"status": delay["status"], "code": error_code(delay),
                   "elapsedMs": delay["elapsed_ms"]}, "504 GATEWAY_TIMEOUT")
        expect_log(rec, group, "dubbo_delay_log", "Dubbo delay 超时日志记录单次尝试",
                   ctx.project, started, trace_of(delay),
                   {"status": "504", "routeId": "demo-dubbo-delay", "errorCode": "GATEWAY_TIMEOUT",
                    "upstreamAttempts": "1"})

        # Forbidden route for key B.
        started = time.time()
        forbidden = gateway_call("POST", "/api/dubbo/add", key_b, payload=[2, 3], timeout=10)
        rec.check(group, "forbidden_route", "key B 无权限路由返回 403 且不调用上游",
                  forbidden["status"] == 403 and error_code(forbidden) == "FORBIDDEN",
                  {"status": forbidden["status"], "code": error_code(forbidden)}, "403 FORBIDDEN")
        expect_log(rec, group, "forbidden_log", "鉴权失败访问日志字段",
                   ctx.project, started, trace_of(forbidden),
                   {"status": "403", "routeId": "demo-dubbo-add", "errorCode": "FORBIDDEN",
                    "authFailure": "forbidden", "upstreamAttempts": "0", "apiKeyId": "-", "owner": "-"})

        # Stop demo A: verify deterministic failures, POST no retry, GET static retry, LB uses B.
        ctx.stop_service("demo-provider-a")
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v2"},
            "demo-provider-v1 removed", timeout=45,
        )
        ctx.wait_nacos_instances(
            "demo-dubbo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v2"},
            "demo-dubbo-v1 removed", timeout=45,
        )
        ctx.wait_service_instance_gauge("demo-provider", 1, timeout=30)
        metrics_before = gateway_metrics_text()
        retry_before = metric_value(metrics_before, "argusgate_http_retries_total",
                                    {"route": "http-post-retry"})
        started = time.time()
        post_retry = gateway_call("POST", "/api/post-retry/echo", key_a, payload={}, timeout=10)
        rec.check(group, "post_no_retry", "POST 到已停止实例返回确定超时错误且不自动重试",
                  post_retry["status"] == 504 and error_code(post_retry) == "GATEWAY_TIMEOUT",
                  {"status": post_retry["status"], "code": error_code(post_retry),
                   "elapsedMs": post_retry["elapsed_ms"]}, "504 GATEWAY_TIMEOUT after route timeout")
        expect_log(rec, group, "post_no_retry_log", "POST 请求上游尝试数为 1",
                   ctx.project, started, trace_of(post_retry),
                   {"status": "504", "routeId": "http-post-retry", "upstreamAttempts": "1",
                    "errorCode": "GATEWAY_TIMEOUT"})
        retry_after_post = metric_value(gateway_metrics_text(), "argusgate_http_retries_total",
                                        {"route": "http-post-retry"})
        rec.check(group, "post_retry_metric", "POST 不增加重试指标",
                  retry_after_post == retry_before, retry_after_post - retry_before, 0)

        started = time.time()
        static_retry = gateway_call("GET", "/api/retry-static/echo", key_a, timeout=15)
        rec.check(group, "get_static_retry", "静态 GET 路由按 max-attempts=3 重试后返回确定错误",
                  static_retry["status"] == 504 and error_code(static_retry) == "GATEWAY_TIMEOUT",
                  {"status": static_retry["status"], "code": error_code(static_retry),
                   "elapsedMs": static_retry["elapsed_ms"]}, "504 GATEWAY_TIMEOUT after 3 attempts")
        expect_log(rec, group, "get_static_retry_log", "静态 GET 重试访问日志 attempts=3",
                   ctx.project, started, trace_of(static_retry),
                   {"status": "504", "routeId": "http-get-retry-static", "upstreamAttempts": "3",
                    "errorCode": "GATEWAY_TIMEOUT"})

        lb_retry = gateway_call("GET", "/api/retry-get/echo?case=lb", key_a, timeout=15)
        rec.check(group, "lb_failover_instance", "停止 v1 后安全 GET 由健康 v2 实例成功处理",
                  lb_retry["status"] == 200,
                  {"status": lb_retry["status"], "elapsedMs": lb_retry["elapsed_ms"]}, 200)

        # Restore demo A before the blocking test and confirm both protocols are back.
        ctx.start_service("demo-provider-a", wait_health=True)
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-provider both versions restored", timeout=60,
        )
        ctx.wait_nacos_instances(
            "demo-dubbo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-dubbo-provider both versions restored", timeout=60,
        )
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)

        # Dubbo blocking call must not block the Netty EventLoop for plain HTTP.
        holder: Dict[str, Any] = {}

        def slow_call() -> None:
            holder["response"] = gateway_call("POST", "/api/dubbo/slow", key_a, payload=[1500], timeout=10)

        thread = threading.Thread(target=slow_call, name="dubbo-slow", daemon=True)
        thread.start()
        time.sleep(0.25)
        http_during = gateway_call("GET", "/api/http/echo?during=dubbo-slow", key_a, timeout=5)
        thread.join(timeout=8)
        slow_response = holder.get("response") or {"status": None}
        rec.check(group, "dubbo_event_loop_isolation", "Dubbo 阻塞调用期间普通 HTTP 仍快速响应",
                  slow_response.get("status") == 200 and http_during["status"] == 200
                  and http_during["elapsed_ms"] < 800.0,
                  {"dubboStatus": slow_response.get("status"),
                   "httpStatus": http_during["status"],
                   "httpElapsedMs": http_during["elapsed_ms"]}, "both 200, HTTP < 800ms")
    except Exception as exc:
        rec.fail(group, "http_dubbo_error", exc)
        try:
            ctx.start_service("demo-provider-a", wait_health=True)
            ctx.start_service("demo-provider-b", wait_health=True)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.3 Redis rate limiting


def group_rate_limit(ctx: VerifyContext) -> None:
    group = "ratelimit"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    key_b = ctx.secrets["api_key_b"]
    try:
        time.sleep(3.2)  # let the API_KEY bucket refill to capacity 3
        before_metrics = gateway_metrics_text()
        allowed_before = metric_value(before_metrics, "argusgate_rate_limit_decisions_total",
                                      {"route": "rate-key", "outcome": "allowed"})
        rejected_before = metric_value(before_metrics, "argusgate_rate_limit_decisions_total",
                                       {"route": "rate-key", "outcome": "rejected"})
        started = time.time()
        responses = parallel_gateway_calls(
            [{"method": "GET", "path": f"/api/rate-key/echo?burst={i}", "key": key_a, "timeout": 10}
             for i in range(10)]
        )
        statuses = [r["status"] for r in responses]
        accepted = sum(1 for status in statuses if status == 200)
        rejected = [r for r in responses if r["status"] == 429]
        rec.check(group, "burst_limit", "并发请求成功数不超过容量与补充量",
                  1 <= accepted <= 4 and len(rejected) >= 1 and all(s in (200, 429) for s in statuses),
                  {"statuses": statuses, "accepted": accepted, "rejected": len(rejected)},
                  "accepted <= 4, rejected >= 1, statuses 200/429")
        rejection = rejected[0] if rejected else {"headers": {}, "json": {}, "status": None}
        headers = rejection.get("headers") or {}
        json_body = rejection.get("json") if isinstance(rejection.get("json"), dict) else {}
        retry_after = headers.get("retry-after", "")
        rate_headers_ok = (
            headers.get("x-ratelimit-limit") == "3"
            and headers.get("x-ratelimit-remaining") == "0"
            and headers.get("x-ratelimit-reset", "").isdigit()
            and headers.get("x-trace-id")
            and str(retry_after).isdigit() and int(str(retry_after)) >= 1
        )
        rec.check(group, "429_headers", "429 带限流头、Retry-After 和 traceId",
                  rejection.get("status") == 429 and json_body.get("code") == "RATE_LIMITED" and rate_headers_ok,
                  {"status": rejection.get("status"), "code": json_body.get("code"),
                   "headers": {k: headers.get(k) for k in
                               ("x-ratelimit-limit", "x-ratelimit-remaining", "x-ratelimit-reset",
                                "retry-after", "x-trace-id")}},
                  "429 RATE_LIMITED + headers")
        expect_log(rec, group, "429_log", "429 访问日志记录限流拒绝且未调用上游",
                   ctx.project, started, trace_of(rejection),
                   {"status": "429", "routeId": "rate-key", "errorCode": "RATE_LIMITED",
                    "rateLimitOutcome": "rejected", "rateLimitDimension": "API_KEY",
                    "rateLimitRemaining": "0", "upstreamAttempts": "0"})
        after_metrics = gateway_metrics_text()
        allowed_delta = metric_value(after_metrics, "argusgate_rate_limit_decisions_total",
                                     {"route": "rate-key", "outcome": "allowed"}) - allowed_before
        rejected_delta = metric_value(after_metrics, "argusgate_rate_limit_decisions_total",
                                      {"route": "rate-key", "outcome": "rejected"}) - rejected_before
        rec.check(group, "rate_metrics", "限流决策指标记录 allowed/rejected 变化",
                  allowed_delta == accepted and rejected_delta == len(rejected),
                  {"allowedDelta": allowed_delta, "rejectedDelta": rejected_delta},
                  {"allowedDelta": accepted, "rejectedDelta": len(rejected)})

        independent = gateway_call("GET", "/api/rate-key/echo?case=key-b", key_b, timeout=10)
        rec.check(group, "key_isolation", "不同 API Key 限流桶互不影响",
                  independent["status"] == 200,
                  {"status": independent["status"],
                   "limit": (independent.get("headers") or {}).get("x-ratelimit-limit")}, 200)
        rec.record(group, "key_a_bucket", "key A 耗尽后 key B 响应头记录",
                   {"keyBRemaining": (independent.get("headers") or {}).get("x-ratelimit-remaining")})

        time.sleep(2.2)  # refill OWNER bucket capacity 2
        owner_calls = [gateway_call("GET", f"/api/rate-owner/echo?seq={i}", key_a, timeout=10) for i in range(3)]
        owner_b = gateway_call("GET", "/api/rate-owner/echo?case=b", key_b, timeout=10)
        owner_statuses = [r["status"] for r in owner_calls]
        rec.check(group, "owner_dimension", "OWNER 维度耗尽后同 owner 429、不同 owner 互不影响",
                  owner_statuses == [200, 200, 429] and owner_b["status"] == 200,
                  {"keyA": owner_statuses, "keyB": owner_b["status"]}, "[200,200,429] then keyB 200")

        # Make sure key A bucket is empty, then hot-update capacity 3 -> 5.
        # The bucket may have refilled while owner/meter/log checks ran, so drain
        # until the first 429 instead of assuming a fixed number of tokens.
        current = None
        drain_statuses = []
        for drain_index in range(12):
            current = gateway_call("GET", f"/api/rate-key/echo?case=drain-{drain_index}", key_a, timeout=10)
            drain_statuses.append(current["status"])
            if current["status"] == 429:
                break
        rec.check(group, "bucket_exhausted", "热更新前 API Key 桶已耗尽",
                  current is not None and current["status"] == 429,
                  {"status": current["status"] if current else None, "drainStatuses": drain_statuses}, 429)
        capacity5 = clone_config(ctx.base_config)
        route_in(capacity5, "rate-key")["rate-limit"]["capacity"] = 5
        published = ctx.publish_config(capacity5, "014A rate-limit capacity 3 -> 5", timeout=60)
        rec.record(group, "hot_update_latency", "配置热更新应用时延观测",
                   {"versionId": published["versionId"], "applyLatencyMs": published["applyLatencyMs"],
                    "configVersion": published["gatewayConfigVersion"]})
        now = time.perf_counter()
        immediate = gateway_call("GET", "/api/rate-key/echo?case=after-update", key_a, timeout=10)
        elapsed_to_call_ms = round((time.perf_counter() - now) * 1000.0, 1)
        immediate_headers = immediate.get("headers") or {}
        rec.check(group, "hot_update_no_reset", "热更新不重置已有令牌桶（耗尽后立即请求仍 429，但使用新容量）",
                  immediate["status"] == 429 and immediate_headers.get("x-ratelimit-limit") == "5"
                  and immediate_headers.get("x-ratelimit-remaining") == "0",
                  {"status": immediate["status"],
                   "headers": {k: immediate_headers.get(k) for k in
                               ("x-ratelimit-limit", "x-ratelimit-remaining")},
                   "callDelayMs": elapsed_to_call_ms},
                  "429, limit=5, remaining=0")
        time.sleep(1.15)
        refilled = gateway_call("GET", "/api/rate-key/echo?case=refilled", key_a, timeout=10)
        rec.check(group, "hot_update_refill", "约 1 秒后按新策略补充令牌并允许请求",
                  refilled["status"] == 200,
                  {"status": refilled["status"],
                   "limit": (refilled.get("headers") or {}).get("x-ratelimit-limit"),
                   "remaining": (refilled.get("headers") or {}).get("x-ratelimit-remaining")}, 200)
        ctx.rollback_to(ctx.base_version_id, "014A restore capacity 3 after hot-update check")
        rec.record(group, "restore_base", "恢复基础限流策略", {"gatewaySourceRevision": ctx.base_prefix})
    except Exception as exc:
        rec.fail(group, "ratelimit_error", exc)
        try:
            ctx.ensure_base()
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.4 config center, Nacos, rollback, audit, drift, PostgreSQL


def group_config_center(ctx: VerifyContext) -> None:
    group = "config_center"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    try:
        ctx.ensure_base()
        pub_before = ctx.center.publication()
        rev_before = int(pub_before["stateRevision"])
        desired_before = (pub_before.get("desiredVersion") or {}).get("versionId")
        nacos_before = ctx.nacos.read_config("argusgate-gateway.json", "ARGUSGATE", ctx.namespace)

        invalid = clone_config(ctx.base_config)
        route_in(invalid, "http-basic")["unknown-field"] = True
        bad = ctx.center.create_draft(invalid, "014A invalid draft expected rejection")
        rec.check(group, "invalid_draft", "草稿校验拒绝未知字段且不创建版本",
                  bad["status"] == 400 and error_code(bad) == "CONFIG_VALIDATION_FAILED"
                  and isinstance((bad.get("json") or {}).get("field"), str),
                  {"status": bad["status"], "code": error_code(bad),
                   "field": (bad.get("json") or {}).get("field"),
                   "message": truncate(redact(bad["text"]), 300)},
                  "400 CONFIG_VALIDATION_FAILED with field")
        pub_after_bad = ctx.center.publication()
        nacos_after_bad = ctx.nacos.read_config("argusgate-gateway.json", "ARGUSGATE", ctx.namespace)
        rec.check(group, "invalid_no_side_effect", "非法草稿不改变版本、发布状态和 Nacos 内容",
                  int(pub_after_bad["stateRevision"]) == rev_before
                  and (pub_after_bad.get("desiredVersion") or {}).get("versionId") == desired_before
                  and nacos_after_bad == nacos_before,
                  {"stateRevision": pub_after_bad.get("stateRevision"),
                   "desiredVersion": (pub_after_bad.get("desiredVersion") or {}).get("versionId")},
                  {"stateRevision": rev_before, "desiredVersion": desired_before})

        started = time.time()
        hot_missing = gateway_call("GET", "/api/hot/echo", key_a, timeout=10)
        rec.check(group, "route_before_publish", "发布新路由前请求返回 404 ROUTE_NOT_FOUND",
                  hot_missing["status"] == 404 and error_code(hot_missing) == "ROUTE_NOT_FOUND",
                  {"status": hot_missing["status"], "code": error_code(hot_missing)}, "404 ROUTE_NOT_FOUND")
        expect_log(rec, group, "route_before_publish_log", "未匹配路由访问日志",
                   ctx.project, started, trace_of(hot_missing),
                   {"status": "404", "routeId": "-", "errorCode": "ROUTE_NOT_FOUND", "upstreamAttempts": "0"})

        v2_config = add_hot_route(ctx.base_config)
        v2 = ctx.publish_config(v2_config, "014A add http-hot route", timeout=60)
        wait_nacos_content(ctx.nacos, ctx.namespace, v2["text"])
        pub_v2 = ctx.center.publication()
        rec.check(group, "publish_v2", "发布新路由后中心、Nacos 与网关配置一致",
                  (pub_v2.get("task") or {}).get("status") == "PUBLISHED"
                  and (pub_v2.get("confirmedVersion") or {}).get("versionId") == v2["versionId"]
                  and v2["gatewaySourceRevision"] == v2["sha256"][:12],
                  {"centerTask": (pub_v2.get("task") or {}).get("status"),
                   "confirmedVersion": (pub_v2.get("confirmedVersion") or {}).get("versionId"),
                   "gatewayConfigVersion": v2["gatewayConfigVersion"],
                   "gatewaySourceRevision": v2["gatewaySourceRevision"],
                   "nacosReadback": "exact match"},
                  {"confirmedVersion": v2["versionId"],
                   "gatewaySourceRevision": v2["sha256"][:12]})
        started = time.time()
        hot_ok = gateway_call("GET", "/api/hot/echo?case=after-publish", key_a, timeout=10)
        rec.check(group, "new_route_active", "发布新路由后新请求成功使用新快照",
                  hot_ok["status"] == 200,
                  {"status": hot_ok["status"],
                   "configVersion": v2["gatewayConfigVersion"]}, 200)
        expect_log(rec, group, "new_route_log", "新路由访问日志记录新 configVersion",
                   ctx.project, started, trace_of(hot_ok),
                   {"status": "200", "routeId": "http-hot",
                    "configVersion": str(v2["gatewayConfigVersion"])})

        # In-flight slow request keeps the snapshot it entered with while V3 is published.
        slow_holder: Dict[str, Any] = {}
        slow_started_at = time.perf_counter()

        def slow_request() -> None:
            slow_holder["response"] = gateway_call("POST", "/api/dubbo/slow", key_a,
                                                   payload=[4000], timeout=10)

        slow_thread = threading.Thread(target=slow_request, name="inflight-slow", daemon=True)
        slow_thread.start()
        time.sleep(0.4)
        v3_config = clone_config(v2_config)
        route_in(v3_config, "demo-gray")["gray"]["candidate-basis-points"] = 7000
        v3 = ctx.publish_config(v3_config, "014A change gray basis points while request in flight", timeout=60)
        slow_thread.join(timeout=10)
        slow_response = slow_holder.get("response") or {"status": None}
        rec.check(group, "inflight_old_snapshot", "在途慢请求继续使用旧快照并成功完成",
                  slow_response.get("status") == 200,
                  {"status": slow_response.get("status"),
                   "elapsedMs": round((time.perf_counter() - slow_started_at) * 1000.0, 1),
                   "publishedConfigVersion": v3["gatewayConfigVersion"]}, 200)
        expect_log(rec, group, "inflight_old_log", "在途请求日志 configVersion 仍为进入时快照",
                   ctx.project, slow_started_at, trace_of(slow_response),
                   {"status": "200", "routeId": "demo-dubbo-slow",
                    "configVersion": str(v2["gatewayConfigVersion"])})

        rollback = ctx.rollback_to(ctx.base_version_id, "014A rollback to initial base version")
        rec.check(group, "rollback_copy", "回滚复制历史内容创建新版本并应用到网关",
                  rollback["versionId"] != ctx.base_version_id
                  and rollback["sourceVersionId"] == ctx.base_version_id
                  and rollback["sha256"] == ctx.base_sha
                  and rollback["gatewaySourceRevision"] == ctx.base_prefix,
                  {"versionId": rollback["versionId"], "sourceVersionId": rollback["sourceVersionId"],
                   "sha256": rollback["sha256"], "gatewaySourceRevision": rollback["gatewaySourceRevision"]},
                  {"sourceVersionId": ctx.base_version_id, "sha256": ctx.base_sha})
        hot_removed = gateway_call("GET", "/api/hot/echo", key_a, timeout=10)
        rec.check(group, "rollback_route_removed", "回滚后新增路由再次返回 404",
                  hot_removed["status"] == 404 and error_code(hot_removed) == "ROUTE_NOT_FOUND",
                  {"status": hot_removed["status"], "code": error_code(hot_removed)}, "404 ROUTE_NOT_FOUND")

        audit = ctx.center.audit(page=0, size=100)
        items = audit.get("items") or []
        actions = {item.get("action") for item in items}
        action_ok = {"CREATE_DRAFT", "PUBLISH_REQUESTED", "ROLLBACK_REQUESTED"} <= actions
        actors = {item.get("actor") for item in items if item.get("action") in
                  ("CREATE_DRAFT", "PUBLISH_REQUESTED", "ROLLBACK_REQUESTED")}
        detail_json = ctx.center.version_detail(v3["versionId"])
        detail_text = json.dumps(detail_json)
        audit_text = json.dumps(audit)
        sensitive = [key_a, ctx.secrets["api_key_b"], ctx.secrets["admin_token"],
                     ctx.secrets["api_key_a_sha256"], ctx.secrets["api_key_b_sha256"]]
        leak = any(secret and (secret in detail_text or secret in audit_text)
                   for secret in sensitive)
        rec.check(group, "audit", "审计包含操作者、版本、动作和结果，版本详情记录原因且不含密钥",
                  action_ok and actors == {"drill-admin"}
                  and detail_json.get("changeReason") == "014A change gray basis points while request in flight"
                  and all(item.get("result") for item in items)
                  and not leak,
                  {"actions": sorted(a for a in actions if a),
                   "actors": sorted(actors),
                   "changeReason": detail_json.get("changeReason"),
                   "sensitiveLeak": leak},
                  "actions/actor/changeReason/result present, no secret")

        # Manual Nacos drift -> center conflict without overwriting Nacos.
        confirmed = ctx.confirmed_id()
        base_text, base_sha, _ = ctx.read_content(confirmed)
        drift_config = clone_config(json.loads(base_text))
        route_in(drift_config, "demo-gray")["gray"]["candidate-basis-points"] = 3001
        drift_text = json.dumps(drift_config, ensure_ascii=False, indent=2) + "\n"
        drift_sha = sha256_hex(drift_text)
        publish_result = ctx.nacos.publish_config(drift_text)
        wait_nacos_content(ctx.nacos, ctx.namespace, drift_text)
        wait_gateway_revision(ctx, drift_sha[:12], timeout=30)
        drift_log = gateway_call("GET", "/api/gray/echo?case=drift", key_a, timeout=10)
        rec.record(group, "manual_drift_applied", "直接写 Nacos 制造语义漂移",
                   {"nacosReadback": publish_result.get("readback_match"),
                    "nacosSha256": drift_sha, "gatewaySourceRevision": drift_sha[:12],
                    "gatewayStatus": drift_log.get("status")})
        post_drift_config = clone_config(ctx.base_config)
        route_in(post_drift_config, "demo-gray")["gray"]["candidate-basis-points"] = 4000
        draft_after_drift = ctx.center.create_draft(post_drift_config, "014A publish against drifted remote")
        if draft_after_drift["status"] != 201:
            raise DrillError(f"draft after drift failed status={draft_after_drift['status']}")
        drift_draft_id = (draft_after_drift["json"] or {}).get("versionId")
        view_now = ctx.center.publication()
        drift_key = f"verify-drift-publish-{int(time.time() * 1000)}"
        publish_after_drift = ctx.center.publish(
            drift_draft_id, int(view_now["stateRevision"]), "014A publish against drifted remote",
            drift_key,
        )
        rec.check(group, "drift_publish_accepted", "漂移后发布请求被异步接受",
                  publish_after_drift["status"] == 202,
                  {"status": publish_after_drift["status"]}, 202)
        settled_drift = center_wait_settled(ctx.center, timeout=60)
        task_drift = settled_drift.get("task") or {}
        blocking = settled_drift.get("blockingTask") or {}
        confirmed_after = (settled_drift.get("confirmedVersion") or {}).get("versionId")
        nacos_after_conflict = ctx.nacos.read_config("argusgate-gateway.json", "ARGUSGATE", ctx.namespace)
        rec.check(group, "drift_conflict", "人工漂移后中心进入 CONFLICT 且不强制覆盖 Nacos",
                  task_drift.get("status") == "CONFLICT"
                  and task_drift.get("lastErrorCode") == "REMOTE_DRIFT"
                  and confirmed_after == confirmed
                  and nacos_after_conflict == drift_text,
                  {"taskStatus": task_drift.get("status"),
                   "lastErrorCode": task_drift.get("lastErrorCode"),
                   "blockingReason": settled_drift.get("blockingReason"),
                   "blockingTaskStatus": blocking.get("status") if blocking else None,
                   "confirmedUnchanged": confirmed_after == confirmed,
                   "nacosStillDrifted": nacos_after_conflict == drift_text},
                  {"taskStatus": "CONFLICT", "lastErrorCode": "REMOTE_DRIFT",
                   "nacosStillDrifted": True})

        # Manual recovery from confirmed canonical content, then republish draft and rollback to base.
        ctx.nacos.publish_config(base_text)
        wait_nacos_content(ctx.nacos, ctx.namespace, base_text)
        wait_gateway_revision(ctx, base_sha[:12], timeout=30)
        recovered_view = ctx.center.publication()
        draft_id = drift_draft_id
        republish = ctx.center.publish(
            draft_id, int(recovered_view["stateRevision"]), "014A republish after manual remote restore",
            f"verify-drift-republish-{int(time.time() * 1000)}",
        )
        rec.check(group, "drift_recovery_publish_accepted", "手工恢复 Nacos 后可重新发布",
                  republish["status"] == 202,
                  {"status": republish["status"], "stateRevision": recovered_view.get("stateRevision")}, 202)
        republish_settled = center_wait_settled(ctx.center, timeout=60)
        republish_task = republish_settled.get("task") or {}
        rec.check(group, "drift_recovery_publish", "恢复后的发布任务完成且网关应用",
                  republish_task.get("status") == "PUBLISHED"
                  and (republish_settled.get("confirmedVersion") or {}).get("versionId") == draft_id,
                  {"taskStatus": republish_task.get("status"),
                   "confirmedVersion": (republish_settled.get("confirmedVersion") or {}).get("versionId")},
                  {"taskStatus": "PUBLISHED", "confirmedVersion": draft_id})
        wait_gateway_revision(ctx, ctx.read_content(draft_id)[1][:12], timeout=30)
        rollback2 = ctx.rollback_to(ctx.base_version_id, "014A rollback after drift recovery")
        rec.check(group, "drift_recovery_rollback", "恢复后回滚到基础内容",
                  rollback2["sourceVersionId"] == ctx.base_version_id
                  and rollback2["sha256"] == ctx.base_sha,
                  {"versionId": rollback2["versionId"], "sourceVersionId": rollback2["sourceVersionId"],
                   "gatewaySourceRevision": rollback2["gatewaySourceRevision"]},
                  {"sha256": ctx.base_sha})

        # PostgreSQL outage: writes fail safely, gateway unaffected, data survives restart.
        versions_before = ctx.center.versions(page=0, size=100)
        audit_before = ctx.center.audit(page=0, size=100)
        confirmed_before_pg = ctx.confirmed_id()
        ctx.stop_service("postgres")
        pg_write_started = time.time()
        gateway_during_pg = gateway_call("GET", "/api/http/echo?case=postgres-down", key_a, timeout=10)
        rec.check(group, "postgres_down_gateway", "PostgreSQL 停止时已有网关流量不受影响",
                  gateway_during_pg["status"] == 200,
                  {"status": gateway_during_pg["status"], "elapsedMs": gateway_during_pg["elapsed_ms"]}, 200)
        center_pg = CenterClient(ctx.secrets["admin_token"], timeout=45.0)
        write_attempt = center_pg.create_draft(clone_config(ctx.base_config),
                                               "014A postgres outage expected failure")
        rec.check(group, "postgres_write_failure", "PostgreSQL 停止时中心写入失败且返回安全错误",
                  write_attempt["status"] == 503 and error_code(write_attempt) == "INFRASTRUCTURE_UNAVAILABLE",
                  {"status": write_attempt["status"], "code": error_code(write_attempt),
                   "error": write_attempt.get("error"), "elapsedMs": write_attempt["elapsed_ms"],
                   "body": truncate(redact(write_attempt.get("text") or ""), 300)},
                  "503 INFRASTRUCTURE_UNAVAILABLE")
        rendered_error = write_attempt.get("text") or ""
        safe_failure = (
            write_attempt["status"] == 503
            and error_code(write_attempt) == "INFRASTRUCTURE_UNAVAILABLE"
            and ctx.env["ARGUSGATE_CENTER_DB_PASSWORD"] not in rendered_error
            and "Exception" not in rendered_error
            and "at com." not in rendered_error
        )
        rec.check(group, "postgres_write_safe_failure", "PostgreSQL 停止时中心写失败响应安全且不含连接/异常细节",
                  safe_failure,
                  {"status": write_attempt["status"], "code": error_code(write_attempt),
                   "body": truncate(redact(rendered_error), 300)},
                  "503 INFRASTRUCTURE_UNAVAILABLE safe body, no credentials or stack")
        rec.record(group, "postgres_write_timing", "PostgreSQL 故障写入失败耗时",
                   {"elapsedMs": round((time.time() - pg_write_started) * 1000.0, 1)})
        ctx.start_service("postgres", wait_health=True)
        wait_until("center API after PostgreSQL restart",
                   lambda: isinstance(ctx.center.versions(page=0, size=5).get("total"), int),
                   timeout=60, interval=1.0)
        versions_after = ctx.center.versions(page=0, size=100)
        audit_after = ctx.center.audit(page=0, size=100)
        rec.check(group, "postgres_recovery", "PostgreSQL 重启后版本、审计和发布状态仍可读且一致",
                  versions_after.get("total") == versions_before.get("total")
                  and audit_after.get("total") == audit_before.get("total")
                  and ctx.confirmed_id() == confirmed_before_pg,
                  {"versionsBefore": versions_before.get("total"),
                   "versionsAfter": versions_after.get("total"),
                   "auditBefore": audit_before.get("total"),
                   "auditAfter": audit_after.get("total"),
                   "confirmedBefore": confirmed_before_pg,
                   "confirmedAfter": ctx.confirmed_id()},
                  "counts and confirmed version unchanged")
    except Exception as exc:
        rec.fail(group, "config_center_error", exc)
        try:
            ctx.start_service("postgres", wait_health=True)
        except Exception:
            pass
        try:
            ctx.ensure_base()
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.5 gray routing


def group_gray(ctx: VerifyContext) -> None:
    group = "gray"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    key_b = ctx.secrets["api_key_b"]
    try:
        ctx.ensure_base()
        # Stable cohort mapping for fixed key IDs.
        key_a_logs = []
        key_b_logs = []
        for i in range(3):
            started = time.time()
            ra = gateway_call("GET", f"/api/gray/echo?ca={i}", key_a, timeout=10)
            la = wait_access_log(ctx.project, started, trace_of(ra)) or {}
            key_a_logs.append(la)
            started = time.time()
            rb = gateway_call("GET", f"/api/gray/echo?cb={i}", key_b, timeout=10)
            lb = wait_access_log(ctx.project, started, trace_of(rb)) or {}
            key_b_logs.append(lb)
            if i == 0:
                rec.record(group, "gray_http_key_a", "key A HTTP 灰度首请求日志",
                           {k: la.get(k) for k in ("status", "grayCohort", "grayVersion",
                                                   "grayFallback", "upstreamInstance")})
                rec.record(group, "gray_http_key_b", "key B HTTP 灰度首请求日志",
                           {k: lb.get(k) for k in ("status", "grayCohort", "grayVersion",
                                                   "grayFallback", "upstreamInstance")})
        stable = all(
            log.get("status") == "200" and log.get("grayCohort") == "candidate"
            and log.get("grayVersion") == "v2" and log.get("grayFallback") == "false"
            and "172.28.0.22#8082#" in str(log.get("upstreamInstance", ""))
            for log in key_a_logs
        ) and all(
            log.get("status") == "200" and log.get("grayCohort") == "baseline"
            and log.get("grayVersion") == "v1" and log.get("grayFallback") == "false"
            and "172.28.0.21#8082#" in str(log.get("upstreamInstance", ""))
            for log in key_b_logs
        )
        rec.check(group, "gray_http_stable", "同一分流键多次请求稳定进入固定版本（HTTP）",
                  stable, {
                      "keyA": [{k: l.get(k) for k in ("grayCohort", "grayVersion", "grayFallback", "upstreamInstance")} for l in key_a_logs],
                      "keyB": [{k: l.get(k) for k in ("grayCohort", "grayVersion", "grayFallback", "upstreamInstance")} for l in key_b_logs],
                  }, "keyA candidate v2, keyB baseline v1")

        started = time.time()
        da = gateway_call("POST", "/api/dubbo/echo", key_a, payload=["gray-a"], timeout=10)
        la_d = wait_access_log(ctx.project, started, trace_of(da)) or {}
        started = time.time()
        db = gateway_call("POST", "/api/dubbo/echo", key_b, payload=["gray-b"], timeout=10)
        lb_d = wait_access_log(ctx.project, started, trace_of(db)) or {}
        rec.check(group, "gray_dubbo_protocol_version", "Dubbo 按协议和版本过滤实例且分桶与 HTTP 一致",
                  da["status"] == 200 and db["status"] == 200
                  and la_d.get("grayCohort") == "candidate" and la_d.get("grayVersion") == "v2"
                  and "172.28.0.22#20880#" in str(la_d.get("upstreamInstance", ""))
                  and lb_d.get("grayCohort") == "baseline" and lb_d.get("grayVersion") == "v1"
                  and "172.28.0.21#20880#" in str(lb_d.get("upstreamInstance", "")),
                  {"keyA": {k: la_d.get(k) for k in ("grayCohort", "grayVersion", "upstreamInstance")},
                   "keyB": {k: lb_d.get(k) for k in ("grayCohort", "grayVersion", "upstreamInstance")}},
                  "keyA candidate v2/.22, keyB baseline v1/.21")

        snapshot_text = json.dumps(gateway_snapshot())
        leak_terms = ["drill-alpha-0003", "drill-beta-0028", "owner-a", "owner-b", key_a, key_b]
        rec.check(group, "snapshot_no_split_key", "配置快照不记录 API Key ID、owner 或原始分流键",
                  not any(term and term in snapshot_text for term in leak_terms),
                  {"leaks": [term for term in leak_terms if term and term in snapshot_text][:0] or
                             [term if i == 0 else f"<secret#{i}>" for i, term in enumerate(leak_terms)
                              if term and term in snapshot_text]},
                  "no split key identifiers")
        metrics_text = gateway_metrics_text()
        gray_decisions = metric_matching(metrics_text, "argusgate_gray_decisions_total", "route=\"demo-gray\"")
        rec.check(group, "gray_metrics", "灰度决策指标按 cohort 区分",
                  any(row["labels"].get("cohort") == "candidate" for row in gray_decisions)
                  and any(row["labels"].get("cohort") == "baseline" for row in gray_decisions),
                  gray_decisions[:6], "candidate and baseline counters")

        # Increase candidate ratio 3000 -> 7000: A stays candidate, B becomes candidate.
        ratio_config = clone_config(ctx.base_config)
        route_in(ratio_config, "demo-gray")["gray"]["candidate-basis-points"] = 7000
        ctx.publish_config(ratio_config, "014A increase gray candidate ratio to 7000", timeout=60)
        started = time.time()
        ra2 = gateway_call("GET", "/api/gray/echo?ratio-a", key_a, timeout=10)
        la2 = wait_access_log(ctx.project, started, trace_of(ra2)) or {}
        started = time.time()
        rb2 = gateway_call("GET", "/api/gray/echo?ratio-b", key_b, timeout=10)
        lb2 = wait_access_log(ctx.project, started, trace_of(rb2)) or {}
        rec.check(group, "gray_ratio_monotonic", "提高候选比例只增加候选集合，不把已有候选打回基线",
                  ra2["status"] == 200 and rb2["status"] == 200
                  and la2.get("grayCohort") == "candidate" and la2.get("grayVersion") == "v2"
                  and lb2.get("grayCohort") == "candidate" and lb2.get("grayVersion") == "v2",
                  {"keyA": {k: la2.get(k) for k in ("grayCohort", "grayVersion")},
                   "keyB": {k: lb2.get(k) for k in ("grayCohort", "grayVersion")}},
                  "both candidate v2")

        # Restore base ratios then stop candidate instances (demo B).
        ctx.rollback_to(ctx.base_version_id, "014A restore gray ratio before fallback checks")
        ctx.stop_service("demo-provider-b")
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1"},
            "demo-provider v2 removed before fallback", timeout=45,
        )
        ctx.wait_service_instance_gauge("demo-provider", 1, timeout=30)
        fallback_before = metric_value(gateway_metrics_text(), "argusgate_gray_outcomes_total",
                                       {"route": "demo-gray", "outcome": "fallback"})
        started = time.time()
        fallback = gateway_call("GET", "/api/gray/echo?fallback=baseline", key_a, timeout=10)
        fallback_log = wait_access_log(ctx.project, started, trace_of(fallback)) or {}
        fallback_after = metric_value(gateway_metrics_text(), "argusgate_gray_outcomes_total",
                                      {"route": "demo-gray", "outcome": "fallback"})
        rec.check(group, "candidate_fallback_baseline", "候选实例全停时按 BASELINE 回退且日志/指标记录 fallback",
                  fallback["status"] == 200 and fallback_log.get("grayCohort") == "candidate"
                  and fallback_log.get("grayVersion") == "v1" and fallback_log.get("grayFallback") == "true"
                  and "172.28.0.21#8082#" in str(fallback_log.get("upstreamInstance", ""))
                  and fallback_after >= fallback_before + 1,
                  {"status": fallback["status"],
                   "log": {k: fallback_log.get(k) for k in
                           ("grayCohort", "grayVersion", "grayFallback", "upstreamInstance")},
                   "metricFallbackDelta": fallback_after - fallback_before},
                  "200 baseline v1 with grayFallback=true")

        fail_config = clone_config(ctx.base_config)
        route_in(fail_config, "demo-gray")["gray"]["fallback"] = "FAIL"
        ctx.publish_config(fail_config, "014A gray fallback FAIL", timeout=60)
        started = time.time()
        strict = gateway_call("GET", "/api/gray/echo?fallback=fail", key_a, timeout=10)
        failed_before = metric_value(gateway_metrics_text(), "argusgate_gray_outcomes_total",
                                     {"route": "demo-gray", "outcome": "failed"})
        failed_after = metric_value(gateway_metrics_text(), "argusgate_gray_outcomes_total",
                                    {"route": "demo-gray", "outcome": "failed"})
        rec.check(group, "candidate_fallback_fail", "候选实例全停且 fallback=FAIL 时明确失败",
                  strict["status"] == 503 and error_code(strict) == "SERVICE_UNAVAILABLE",
                  {"status": strict["status"], "code": error_code(strict),
                   "elapsedMs": strict["elapsed_ms"]}, "503 SERVICE_UNAVAILABLE")
        rec.record(group, "gray_failed_metric", "fallback=FAIL 指标观测",
                   {"failedMetricBefore": failed_before, "failedMetricAfter": failed_after})

        ctx.start_service("demo-provider-b", wait_health=True)
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-provider v2 restored", timeout=60,
        )
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)
        ctx.rollback_to(ctx.base_version_id, "014A restore BASELINE fallback")

        # Baseline unavailable must not spill over to candidate.
        ctx.stop_service("demo-provider-a")
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v2"},
            "demo-provider v1 removed before baseline failure", timeout=45,
        )
        ctx.wait_service_instance_gauge("demo-provider", 1, timeout=30)
        started = time.time()
        baseline_fail = gateway_call("GET", "/api/gray/echo?baseline=down", key_b, timeout=10)
        baseline_log = wait_access_log(ctx.project, started, trace_of(baseline_fail)) or {}
        candidate_still = gateway_call("GET", "/api/gray/echo?candidate=up", key_a, timeout=10)
        rec.check(group, "baseline_no_overflow", "基线实例失败不溢出到候选，候选请求仍可成功",
                  baseline_fail["status"] == 503 and error_code(baseline_fail) == "SERVICE_UNAVAILABLE"
                  and baseline_log.get("grayCohort") == "baseline"
                  and candidate_still["status"] == 200,
                  {"baselineStatus": baseline_fail["status"], "baselineCode": error_code(baseline_fail),
                   "baselineLogCohort": baseline_log.get("grayCohort"),
                   "candidateStatus": candidate_still["status"]},
                  {"baseline": "503 SERVICE_UNAVAILABLE", "candidate": 200})
    except Exception as exc:
        rec.fail(group, "gray_error", exc)
    finally:
        for service in ("demo-provider-a", "demo-provider-b"):
            try:
                ctx.start_service(service, wait_health=True)
            except Exception:
                pass
        try:
            ctx.ensure_base()
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.6 LLM non-stream and quota


def group_llm_nonstream(ctx: VerifyContext) -> None:
    group = "llm_nonstream"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    key_b = ctx.secrets["api_key_b"]
    try:
        ctx.ensure_base()
        flush_redis(ctx)
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        wait_service_instance_gauge_skip = False  # noqa: F841
        # Make sure service instances are ready for all other routes.
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)

        started = time.time()
        response = gateway_call("POST", "/v1/chat/completions", key_a,
                                payload=chat_payload(16), timeout=15)
        parsed = response.get("json") if isinstance(response.get("json"), dict) else {}
        usage = parsed.get("usage") if isinstance(parsed.get("usage"), dict) else {}
        primary_stats = fake_stats("primary")
        fallback_stats = fake_stats("fallback")
        primary_model = model_stats(primary_stats, "model-a")
        fallback_model = model_stats(fallback_stats, "model-b")
        rec.check(group, "normal_primary", "正常请求返回逻辑模型名，provider 收到部署模型名",
                  response["status"] == 200 and parsed.get("model") == "chat-default"
                  and (response["headers"] or {}).get("x-argusgate-deployment") == "primary"
                  and primary_stats.get("requests") == 1 and fallback_stats.get("requests") == 0
                  and primary_model.get("requests") == 1 and set((primary_stats.get("models") or {}).keys()) == {"model-a"},
                  {"status": response["status"], "model": parsed.get("model"),
                   "deployment": (response["headers"] or {}).get("x-argusgate-deployment"),
                   "usage": usage,
                   "primaryRequests": primary_stats.get("requests"),
                   "primaryModels": list((primary_stats.get("models") or {}).keys()),
                   "fallbackRequests": fallback_stats.get("requests")},
                  {"status": 200, "model": "chat-default", "deployment": "primary",
                   "primaryModels": ["model-a"]})
        rec.check(group, "normal_usage", "usage 10/5/15 按实际值返回",
                  usage.get("prompt_tokens") == 10 and usage.get("completion_tokens") == 5
                  and usage.get("total_tokens") == 15,
                  usage, {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15})
        expect_log(rec, group, "normal_log", "非流式 LLM 访问日志字段与成本结算",
                   ctx.project, started, trace_of(response),
                   {"status": "200", "routeId": "chat", "llmModel": "chat-default",
                    "llmDeployment": "primary", "llmStream": "false", "promptTokens": "10",
                    "completionTokens": "5", "totalTokens": "15", "costMicrounits": "5",
                    "quotaResult": "settled", "failover": "false", "streamResult": "none",
                    "usage_unknown": "false"}, quota_result_allowed=("reserved", "settled"))

        before_forged = fake_stats("primary").get("requests")
        forged = gateway_call("POST", "/v1/chat/completions", key_a,
                              payload=chat_payload(16, extra={
                                  "provider": "provider-b", "base_url": "http://evil.invalid",
                                  "provider_api_key": "forged-key", "api_key": "forged",
                              }), timeout=10)
        after_forged = fake_stats("primary").get("requests")
        rec.check(group, "forged_control_fields", "客户端伪造 provider/地址/凭据控制字段被拒绝且不调用 provider",
                  forged["status"] == 400 and error_code(forged) == "BAD_REQUEST"
                  and after_forged == before_forged,
                  {"status": forged["status"], "code": error_code(forged),
                   "providerRequestsDelta": after_forged - before_forged}, "400 BAD_REQUEST, delta 0")

        fake_state("primary", prompt_tokens=100, completion_tokens=20)
        varied = gateway_call("POST", "/v1/chat/completions", key_a,
                              payload=chat_payload(16), timeout=15)
        varied_usage = (varied.get("json") or {}).get("usage") if isinstance(varied.get("json"), dict) else {}
        started = time.time()
        # Send one more tiny call to capture variably priced usage cleanly; use first trace already lost.
        # Re-read the varied response header trace captured before (headers still in varied).
        rec.check(group, "varied_usage", "usage 按实际值结算且分别按输入/输出价格计算成本",
                  varied["status"] == 200 and (varied_usage or {}).get("prompt_tokens") == 100
                  and (varied_usage or {}).get("completion_tokens") == 20,
                  {"status": varied["status"], "usage": varied_usage}, {"prompt": 100, "completion": 20})
        # Log lookup for varied request (trace may be slightly before started variable).
        expect_log(rec, group, "varied_cost_log", "成本 27 = ceil(100*150000/1e6)+ceil(20*600000/1e6)",
                   ctx.project, time.time() - 10, trace_of(varied),
                   {"status": "200", "llmDeployment": "primary", "promptTokens": "100",
                    "completionTokens": "20", "totalTokens": "120", "costMicrounits": "27",
                    "quotaResult": "settled"}, quota_result_allowed=("reserved", "settled"))
        fake_state("primary", prompt_tokens=10, completion_tokens=5)

        # Concurrent quota admission: only one of two reservations fits under remaining 165.
        fake_reset("primary", "stats")
        fake_reset("fallback", "stats")
        fake_state("primary", first_byte_delay_ms=800)
        quota_rejected_before = metric_value(gateway_metrics_text(), "argusgate_llm_quota_total",
                                             {"result": "rejected"})
        concurrent = parallel_gateway_calls([
            {"method": "POST", "path": "/v1/chat/completions", "key": key_a,
             "payload": chat_payload(64), "timeout": 15},
            {"method": "POST", "path": "/v1/chat/completions", "key": key_a,
             "payload": chat_payload(64), "timeout": 15},
        ])
        statuses = [r["status"] for r in concurrent]
        rejected = [r for r in concurrent if r["status"] == 429]
        admitted = [r for r in concurrent if r["status"] == 200]
        provider_requests = fake_stats("primary").get("requests")
        fake_state("primary", first_byte_delay_ms=0)
        quota_rejected_after = metric_value(gateway_metrics_text(), "argusgate_llm_quota_total",
                                            {"result": "rejected"})
        rec.check(group, "concurrent_quota", "并发请求不能突破每日 Token 配额且配额不足不调用 provider",
                  len(admitted) == 1 and len(rejected) == 1 and provider_requests == 1
                  and error_code(rejected[0]) == "LLM_QUOTA_EXCEEDED"
                  and str((rejected[0].get("headers") or {}).get("retry-after", "")).isdigit()
                  and int((rejected[0].get("headers") or {}).get("retry-after", "0")) >= 1
                  and quota_rejected_after >= quota_rejected_before + 1,
                  {"statuses": statuses, "providerRequests": provider_requests,
                   "rejectedCode": error_code(rejected[0]) if rejected else None,
                   "rejectedRetryAfter": (rejected[0].get("headers") or {}).get("retry-after") if rejected else None,
                   "quotaRejectedDelta": quota_rejected_after - quota_rejected_before},
                  {"statuses": [200, 429], "providerRequests": 1})
        if rejected:
            expect_log(rec, group, "quota_rejected_log", "配额拒绝访问日志记录拒绝且未调用上游",
                       ctx.project, time.time() - 20, trace_of(rejected[0]),
                       {"status": "429", "routeId": "chat", "errorCode": "LLM_QUOTA_EXCEEDED",
                        "quotaResult": "rejected", "upstreamAttempts": "0"})

        # Sequential exhaustion: provider call count must stay equal to admitted count.
        fake_reset("primary", "stats")
        seq_statuses = []
        seq_provider_delta = None
        last_rejected = None
        for i in range(12):
            r = gateway_call("POST", "/v1/chat/completions", key_a,
                             payload=chat_payload(64), timeout=15)
            seq_statuses.append(r["status"])
            if r["status"] == 429:
                last_rejected = r
                seq_provider_delta = fake_stats("primary").get("requests")
                break
        allowed_seq = sum(1 for status in seq_statuses if status == 200)
        rec.check(group, "sequential_exhaustion", "配额耗尽返回 LLM_QUOTA_EXCEEDED 且最后一次不调用 provider",
                  last_rejected is not None and error_code(last_rejected) == "LLM_QUOTA_EXCEEDED"
                  and seq_provider_delta == allowed_seq and allowed_seq >= 0,
                  {"statuses": seq_statuses, "allowed": allowed_seq,
                   "providerRequests": seq_provider_delta},
                  "eventual 429 with providerRequests == allowed")

        key_b_response = gateway_call("POST", "/v1/chat/completions", key_b,
                                      payload=chat_payload(16), timeout=15)
        rec.check(group, "owner_isolation", "不同 owner 配额桶互不影响",
                  key_b_response["status"] == 200,
                  {"status": key_b_response["status"], "model": (key_b_response.get("json") or {}).get("model")},
                  200)

        # Raise quota for remaining LLM fault and SSE scenarios.
        quota_config = clone_config(ctx.base_config)
        llm_model = route_in(quota_config, "chat")["llm"]["models"][0]
        llm_model["quota"]["token-limit"] = 100000
        quota_published = ctx.publish_config(quota_config, "014A raise LLM quota for failover/SSE scenarios", timeout=60)
        rec.record(group, "quota_config_published", "发布高配额配置供后续 LLM 场景使用",
                   {"versionId": quota_published["versionId"],
                    "configVersion": quota_published["gatewayConfigVersion"]})

        # Primary 503 -> exactly one fallback call, cost uses provider-b prices.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", status=503)
        started = time.time()
        failover = gateway_call("POST", "/v1/chat/completions", key_a,
                                payload=chat_payload(16), timeout=15)
        p_stat = model_stats(fake_stats("primary"), "model-a")
        f_stat = model_stats(fake_stats("fallback"), "model-b")
        failover_usage = (failover.get("json") or {}).get("usage") if isinstance(failover.get("json"), dict) else {}
        rec.check(group, "failover_http_503", "primary 返回可切换状态时只调用 fallback 一次并结算 fallback 成本",
                  failover["status"] == 200
                  and (failover["headers"] or {}).get("x-argusgate-deployment") == "fallback"
                  and (failover.get("json") or {}).get("model") == "chat-default"
                  and p_stat.get("requests") == 1 and f_stat.get("requests") == 1
                  and p_stat.get("failed_status") >= 1 and f_stat.get("completed") == 1,
                  {"status": failover["status"],
                   "deployment": (failover["headers"] or {}).get("x-argusgate-deployment"),
                   "model": (failover.get("json") or {}).get("model"),
                   "usage": failover_usage, "primary": p_stat, "fallback": f_stat},
                  {"status": 200, "deployment": "fallback", "primaryRequests": 1, "fallbackRequests": 1})
        failover_log = expect_log(rec, group, "failover_log", "fallback 日志记录部署、成本 6 与 failover=true",
                                  ctx.project, started, trace_of(failover),
                                  {"status": "200", "llmDeployment": "fallback", "llmStream": "false",
                                   "promptTokens": "10", "completionTokens": "5", "totalTokens": "15",
                                   "costMicrounits": "6", "quotaResult": "settled", "failover": "true",
                                   "streamResult": "none"}, quota_result_allowed=("reserved", "settled"))
        failover_metrics = metric_matching(gateway_metrics_text(), "argusgate_llm_failover_total")
        rec.check(group, "failover_metric", "failover 指标记录 http_503 原因",
                  any(row["labels"].get("reason") == "http_503" for row in failover_metrics),
                  failover_metrics, "reason=http_503")

        # Error response carrying valid usage: bill once, no fallback.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", status=500, error_with_usage=True)
        started = time.time()
        usage_error = gateway_call("POST", "/v1/chat/completions", key_a,
                                   payload=chat_payload(16), timeout=15)
        p_err = model_stats(fake_stats("primary"), "model-a")
        f_err = model_stats(fake_stats("fallback"), "model-b")
        rec.check(group, "error_with_usage_no_retry", "已返回 usage 的错误不触发第二次生成而是直接报错",
                  usage_error["status"] == 503 and error_code(usage_error) == "SERVICE_UNAVAILABLE"
                  and p_err.get("requests") == 1 and f_err.get("requests") == 0,
                  {"status": usage_error["status"], "code": error_code(usage_error),
                   "primary": p_err, "fallback": f_err},
                  {"status": 503, "code": "SERVICE_UNAVAILABLE", "fallbackRequests": 0})
        err_log = expect_log(rec, group, "error_with_usage_log", "错误响应 usage 按 primary 成本结算且 failover=false",
                             ctx.project, started, trace_of(usage_error),
                             {"status": "503", "llmDeployment": "primary", "promptTokens": "10",
                              "completionTokens": "5", "totalTokens": "15", "costMicrounits": "5",
                              "quotaResult": "settled", "failover": "false"},
                             quota_result_allowed=("reserved", "settled"))
        failover_after = metric_matching(gateway_metrics_text(), "argusgate_llm_failover_total")
        rec.record(group, "error_with_usage_metrics", "错误响应 usage 后的 failover 指标",
                   {"metricRows": failover_after[:4]})
        rec.record(group, "error_with_usage_log_fields", "错误响应 usage 关键日志补充",
                   {k: err_log.get(k) for k in ("usage_unknown", "usageMismatch", "streamResult", "errorCode")})
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
    except Exception as exc:
        rec.fail(group, "llm_nonstream_error", exc)
        try:
            fake_state("primary", status=200, first_byte_delay_ms=0, error_with_usage=False,
                       prompt_tokens=10, completion_tokens=5)
            fake_state("fallback", status=200, first_byte_delay_ms=0, error_with_usage=False,
                       prompt_tokens=10, completion_tokens=5)
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.7 LLM SSE


def sse_types(events: List[Dict[str, Any]]) -> List[str]:
    return [event.get("type", "?") for event in events]


def group_llm_sse(ctx: VerifyContext) -> None:
    group = "llm_sse"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    try:
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)
        flush_redis(ctx)
        # normal SSE with heartbeat, usage and DONE ordering
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=2, event_interval_ms=100, heartbeat=True)
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=15)
        trace_id = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=15)
        total_ms = sse.elapsed_ms()
        sse.close()
        types = sse_types(events)
        content_events = [e for e in events if e.get("type") == "content"]
        usage_events = [e for e in events if e.get("type") == "usage"]
        usage = usage_events[0].get("usage") if usage_events else {}
        rec.check(group, "normal_order", "SSE 首个内容事件早于流结束，心跳/usage/DONE 顺序正确",
                  sse.status == 200
                  and sse.headers.get("content-type", "").startswith("text/event-stream")
                  and sse.headers.get("x-argusgate-deployment") == "primary"
                  and types == ["content", "heartbeat", "content", "usage", "done"]
                  and bool(content_events) and content_events[0]["t_ms"] < total_ms,
                  {"status": sse.status, "contentType": sse.headers.get("content-type"),
                   "deployment": sse.headers.get("x-argusgate-deployment"),
                   "types": types, "totalMs": total_ms,
                   "firstContentMs": content_events[0]["t_ms"] if content_events else None,
                   "usage": usage},
                  {"types": ["content", "heartbeat", "content", "usage", "done"]})
        p_stat = model_stats(fake_stats("primary"), "model-a")
        rec.check(group, "normal_provider", "正常 SSE provider 只生成一次且 usage 10/5/15",
                  p_stat.get("requests") == 1 and p_stat.get("completed") == 1
                  and usage.get("prompt_tokens") == 10 and usage.get("completion_tokens") == 5
                  and usage.get("total_tokens") == 15,
                  {"provider": p_stat, "usage": usage}, "completed 1, usage 10/5/15")
        expect_log(rec, group, "normal_log", "SSE 完成日志字段与成本结算",
                   ctx.project, started, trace_id,
                   {"status": "200", "llmStream": "true", "llmDeployment": "primary",
                    "promptTokens": "10", "completionTokens": "5", "totalTokens": "15",
                    "costMicrounits": "5", "quotaResult": "settled", "streamResult": "completed",
                    "usage_unknown": "false", "failover": "false"},
                   quota_result_allowed=("reserved", "settled"))
        active = metric_value(gateway_metrics_text(), "argusgate_llm_streams_active")
        rec.check(group, "normal_active_released", "SSE 结束后活动流计数归零", active == 0, active, 0)

        # Primary first-byte timeout before first complete event -> fallback.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", first_byte_delay_ms=1500)
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=15)
        trace_id = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=15)
        elapsed = sse.elapsed_ms()
        sse.close()
        p_stat = model_stats(fake_stats("primary"), "model-a")
        f_stat = model_stats(fake_stats("fallback"), "model-b")
        rec.check(group, "first_byte_timeout_failover", "primary 首字节超时后切换 fallback 且只生成一次",
                  sse.status == 200
                  and sse.headers.get("x-argusgate-deployment") == "fallback"
                  and "content" in sse_types(events) and "done" in sse_types(events)
                  and p_stat.get("first_event_written") == 0
                  and f_stat.get("requests") == 1 and f_stat.get("completed") == 1,
                  {"status": sse.status, "deployment": sse.headers.get("x-argusgate-deployment"),
                   "types": sse_types(events), "elapsedMs": elapsed,
                   "primary": p_stat, "fallback": f_stat},
                  {"deployment": "fallback", "primaryFirstEvents": 0, "fallbackCompleted": 1})
        expect_log(rec, group, "first_byte_timeout_log", "首字节超时切换日志记录 fallback 与 failover=true",
                   ctx.project, started, trace_id,
                   {"status": "200", "llmDeployment": "fallback", "llmStream": "true",
                    "streamResult": "completed", "quotaResult": "settled", "failover": "true"},
                   quota_result_allowed=("reserved", "settled"))
        metrics = metric_matching(gateway_metrics_text(), "argusgate_llm_failover_total",
                                  "first_byte_timeout")
        rec.check(group, "first_byte_timeout_metric", "failover 指标记录 first_byte_timeout",
                  bool(metrics), metrics, "first_byte_timeout counter present")

        # Primary disconnect before first event -> fallback.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", disconnect_mode="BEFORE_FIRST_EVENT")
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=15)
        trace_id = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=15)
        sse.close()
        p_stat = model_stats(fake_stats("primary"), "model-a")
        f_stat = model_stats(fake_stats("fallback"), "model-b")
        rec.check(group, "disconnect_before_event_failover", "primary 首事件前断开后切换 fallback",
                  sse.status == 200
                  and sse.headers.get("x-argusgate-deployment") == "fallback"
                  and p_stat.get("dropped_before_first_event") == 1
                  and p_stat.get("first_event_written") == 0
                  and f_stat.get("requests") == 1 and f_stat.get("completed") == 1,
                  {"status": sse.status, "deployment": sse.headers.get("x-argusgate-deployment"),
                   "types": sse_types(events), "primary": p_stat, "fallback": f_stat},
                  {"deployment": "fallback", "droppedBeforeFirstEvent": 1, "fallbackCompleted": 1})
        expect_log(rec, group, "disconnect_before_event_log", "首事件前断开切换日志",
                   ctx.project, started, trace_id,
                   {"status": "200", "llmDeployment": "fallback", "streamResult": "completed",
                    "failover": "true", "quotaResult": "settled"},
                   quota_result_allowed=("reserved", "settled"))
        metrics = metric_matching(gateway_metrics_text(), "argusgate_llm_failover_total")
        rec.record(group, "disconnect_before_event_metric", "首事件前断开 failover 指标",
                   metrics[:4])

        # Primary disconnects after first event: no fallback, no concatenation.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=5, event_interval_ms=100,
                   disconnect_mode="AFTER_EVENTS", disconnect_after_events=2)
        acc_before = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                  {"result": "conservative"})
        missing_before = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                      {"result": "usage_missing"})
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=15)
        trace_id = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=15)
        elapsed = sse.elapsed_ms()
        sse.close()
        f_stat = model_stats(fake_stats("fallback"), "model-b")
        acc_after = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                 {"result": "conservative"})
        missing_after = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                     {"result": "usage_missing"})
        rec.check(group, "after_event_disconnect_no_fallback", "已输出事件后 provider 断开不拼接 fallback",
                  "content" in sse_types(events) and "done" not in sse_types(events)
                  and "usage" not in sse_types(events)
                  and f_stat.get("requests") == 0
                  and acc_after >= acc_before + 1 and missing_after >= missing_before + 1,
                  {"types": sse_types(events), "elapsedMs": elapsed, "fallback": f_stat,
                   "conservativeDelta": acc_after - acc_before,
                   "usageMissingDelta": missing_after - missing_before},
                  {"fallbackRequests": 0, "no done/usage": True, "conservativeDelta >= 1": True})
        expect_log(rec, group, "after_event_disconnect_log", "已输出事件后断开记录 aborted/usage_unknown 并保守结算",
                   ctx.project, started, trace_id,
                   {"status": "200", "llmDeployment": "primary", "llmStream": "true",
                    "streamResult": "aborted", "failover": "false", "usage_unknown": "true",
                    "quotaResult": "settled"}, quota_result_allowed=("reserved", "settled"))
        log_row = find_access_log(ctx.project, started, trace_id) or {}
        rec.record(group, "after_event_disconnect_fields", "已输出事件后断开日志补充",
                   {k: log_row.get(k) for k in ("conservative", "promptTokens", "completionTokens",
                                                 "totalTokens", "costMicrounits", "errorCode")})
        fake_reset("primary", "all")
        fake_reset("fallback", "all")

        # Client cancellation: provider cancelled, quota settled once.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=20, event_interval_ms=100)
        quota_metrics_before = gateway_metrics_text()
        quota_total_before = metric_value(quota_metrics_before, "argusgate_llm_quota_total")
        quota_errors_before = metric_value(quota_metrics_before, "argusgate_llm_quota_errors_total")
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=15)
        trace_id = sse.headers.get("x-trace-id")
        first = None
        for _ in range(3):
            event = sse.next_event()
            if event and event.get("type") == "content":
                first = event
                break
        sse.close()
        cancelled_log = wait_access_log(ctx.project, time.time() - 20, trace_id, timeout=10) or {}
        wait_until("provider cancel after client close",
                   lambda: model_stats(fake_stats("primary"), "model-a").get("cancelled", 0) >= 1
                   and fake_stats("primary").get("active_requests") == 0,
                   timeout=10, interval=0.2)
        wait_until("active streams zero after cancel",
                   lambda: metric_value(gateway_metrics_text(), "argusgate_llm_streams_active") == 0,
                   timeout=10, interval=0.2)
        quota_metrics_after = gateway_metrics_text()
        quota_total_after = metric_value(quota_metrics_after, "argusgate_llm_quota_total")
        quota_errors_after = metric_value(quota_metrics_after, "argusgate_llm_quota_errors_total")
        p_stat = model_stats(fake_stats("primary"), "model-a")
        f_stat = model_stats(fake_stats("fallback"), "model-b")
        rec.check(group, "client_cancel", "客户端取消后 provider 被取消，配额只结算一次",
                  first is not None and p_stat.get("cancelled", 0) >= 1
                  and f_stat.get("requests") == 0
                  and quota_total_after - quota_total_before == 1
                  and quota_errors_after == quota_errors_before
                  and cancelled_log.get("streamResult") == "cancelled"
                  and cancelled_log.get("quotaResult") in ("reserved", "settled")
                  and cancelled_log.get("failover") == "false",
                  {"firstContent": bool(first), "provider": p_stat, "fallback": f_stat,
                   "quotaTotalDelta": quota_total_after - quota_total_before,
                   "quotaErrorsDelta": quota_errors_after - quota_errors_before,
                   "log": {k: cancelled_log.get(k) for k in
                           ("streamResult", "quotaResult", "failover", "status", "errorCode")}},
                  {"cancelled >= 1": True, "quotaTotalDelta": 1, "quotaErrorsDelta": 0,
                   "streamResult": "cancelled"})

        # Slow client backpressure: bounded memory/active stream while not reading.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=200, content_bytes=65536, event_interval_ms=0)
        heap_before = metric_value(gateway_metrics_text(), "jvm_memory_used_bytes", {"area": "heap"})
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=20)
        trace_slow = sse.headers.get("x-trace-id")
        first_slow = None
        for _ in range(3):
            event = sse.next_event()
            if event and event.get("type") == "content":
                first_slow = event
                break
        time.sleep(1.5)
        active_during = fake_stats("primary").get("active_requests")
        streams_during = metric_value(gateway_metrics_text(), "argusgate_llm_streams_active")
        heap_during = metric_value(gateway_metrics_text(), "jvm_memory_used_bytes", {"area": "heap"})
        sse.close()
        wait_until("provider active zero after backpressure close",
                   lambda: fake_stats("primary").get("active_requests") == 0, timeout=10, interval=0.2)
        wait_until("active streams zero after backpressure close",
                   lambda: metric_value(gateway_metrics_text(), "argusgate_llm_streams_active") == 0,
                   timeout=10, interval=0.2)
        heap_delta = heap_during - heap_before
        rec.check(group, "slow_client_backpressure", "慢客户端背压期间活动流受限且不无界缓存事件",
                  first_slow is not None and streams_during == 1 and active_during == 1
                  and heap_delta < 96 * 1024 * 1024
                  and fake_stats("primary").get("active_requests") == 0,
                  {"firstContent": bool(first_slow), "providerActiveDuring": active_during,
                   "streamsActiveDuring": streams_during, "heapDeltaBytes": int(heap_delta),
                   "providerStats": fake_stats("primary")},
                  "active=1 during pause, heap delta < 96MiB, released after close")

        # Idle timeout: provider interval 2.5s > gateway idle timeout 2s.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=5, event_interval_ms=2500)
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=12)
        trace_idle = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=10)
        idle_elapsed = sse.elapsed_ms()
        sse.close()
        idle_log = wait_access_log(ctx.project, started, trace_idle, timeout=8) or {}
        rec.check(group, "idle_timeout", "空闲超时终止流并释放连接",
                  1800 <= idle_elapsed <= 4500 and idle_log.get("streamResult") == "idle_timeout"
                  and fake_stats("fallback").get("requests") == 0
                  and metric_value(gateway_metrics_text(), "argusgate_llm_streams_active") == 0,
                  {"elapsedMs": idle_elapsed, "types": sse_types(events),
                   "log": {k: idle_log.get(k) for k in ("streamResult", "errorCode", "status", "quotaResult")},
                   "fallbackRequests": fake_stats("fallback").get("requests")},
                  "streamResult=idle_timeout ~2s, released")

        # Max duration: provider fast events 100 x 200ms, gateway max-duration 5s.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", stream_events=100, event_interval_ms=200)
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=12)
        trace_max = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=10)
        max_elapsed = sse.elapsed_ms()
        sse.close()
        max_log = wait_access_log(ctx.project, started, trace_max, timeout=8) or {}
        rec.check(group, "max_duration", "总时长上限终止流并释放连接",
                  4300 <= max_elapsed <= 7000 and max_log.get("streamResult") == "max_duration"
                  and fake_stats("fallback").get("requests") == 0
                  and metric_value(gateway_metrics_text(), "argusgate_llm_streams_active") == 0,
                  {"elapsedMs": max_elapsed, "eventsReceived": len(events),
                   "log": {k: max_log.get(k) for k in ("streamResult", "errorCode", "status", "quotaResult")},
                   "fallbackRequests": fake_stats("fallback").get("requests")},
                  "streamResult=max_duration ~5s, released")

        # Missing usage on completed stream: conservative settlement, explicit log/metric.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", omit_usage=True, stream_events=2, event_interval_ms=0)
        acc_before = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                  {"result": "conservative"})
        missing_before = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                      {"result": "usage_missing"})
        started = time.time()
        sse = open_sse(chat_payload(16, stream=True), key_a, timeout=12)
        trace_missing = sse.headers.get("x-trace-id")
        events = sse.read_all(timeout=10)
        sse.close()
        missing_log = wait_access_log(ctx.project, started, trace_missing, timeout=8) or {}
        acc_after = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                 {"result": "conservative"})
        missing_after = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                     {"result": "usage_missing"})
        rec.check(group, "missing_usage_conservative", "usage 缺失时保守结算并在日志/指标记录终止原因",
                  sse.status == 200 and sse_types(events) == ["content", "content", "done"]
                  and missing_log.get("streamResult") == "completed"
                  and missing_log.get("usage_unknown") == "true"
                  and missing_log.get("quotaResult") in ("reserved", "settled")
                  and missing_log.get("costMicrounits") == "-"
                  and missing_log.get("promptTokens") == "-"
                  and missing_log.get("completionTokens") == "-"
                  and acc_after >= acc_before + 1 and missing_after >= missing_before + 1,
                  {"types": sse_types(events),
                   "log": {k: missing_log.get(k) for k in
                           ("streamResult", "usage_unknown", "conservative", "quotaResult",
                            "costMicrounits", "promptTokens", "completionTokens", "errorCode")},
                   "accountingDelta": {"conservative": acc_after - acc_before,
                                       "usage_missing": missing_after - missing_before}},
                  "usage_unknown=true, conservative settlement, no token/cost values")
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
    except Exception as exc:
        rec.fail(group, "llm_sse_error", exc)
        try:
            fake_reset("primary", "all")
            fake_reset("fallback", "all")
        except Exception:
            pass


# ---------------------------------------------------------------------------
# 8.8 fault and recovery matrix


def group_fault_matrix(ctx: VerifyContext) -> None:
    group = "fault_matrix"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    key_b = ctx.secrets["api_key_b"]
    try:
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)
        flush_redis(ctx)

        # All demos stopped: 503 without circuit failure accounting.
        events_before = metric_value(gateway_metrics_text(), "argusgate_instance_health_events_total")
        ctx.stop_service("demo-provider-a")
        ctx.stop_service("demo-provider-b")
        ctx.wait_nacos_instances("demo-provider", lambda items: len(items) == 0,
                                 "demo-provider empty after all demos stopped", timeout=45)
        ctx.wait_nacos_instances("demo-dubbo-provider", lambda items: len(items) == 0,
                                 "demo-dubbo-provider empty after all demos stopped", timeout=45)
        ctx.wait_service_instance_gauge("demo-provider", 0, timeout=30)
        started = time.time()
        no_instances = gateway_call("GET", "/api/http/echo?case=no-instances", key_a, timeout=10)
        no_instances_log = wait_access_log(ctx.project, started, trace_of(no_instances)) or {}
        events_after = metric_value(gateway_metrics_text(), "argusgate_instance_health_events_total")
        rec.check(group, "all_demos_down", "全部 demo 停止后返回 503 且不误记实例健康失败",
                  no_instances["status"] == 503
                  and error_code(no_instances) == "SERVICE_UNAVAILABLE"
                  and no_instances_log.get("upstreamAttempts") == "0"
                  and events_after == events_before,
                  {"status": no_instances["status"], "code": error_code(no_instances),
                   "logAttempts": no_instances_log.get("upstreamAttempts"),
                   "healthEventsDelta": events_after - events_before},
                  {"status": 503, "attempts": 0, "healthEventsDelta": 0})
        ctx.start_service("demo-provider-a", wait_health=True)
        ctx.start_service("demo-provider-b", wait_health=True)
        ctx.wait_nacos_instances(
            "demo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-provider restored after all-down", timeout=60,
        )
        ctx.wait_nacos_instances(
            "demo-dubbo-provider",
            lambda items: {str((i.get("metadata") or {}).get("argusgate.service.version")) for i in items} == {"v1", "v2"},
            "demo-dubbo-provider restored after all-down", timeout=60,
        )
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)

        # Redis stop with FAIL_OPEN (current env default).
        current_mode = read_env_file(ctx.env_path).get("DRILL_REDIS_FAILURE_MODE", "FAIL_OPEN")
        rec.record(group, "redis_mode_precondition", "Redis 故障演练开始前模式",
                   {"mode": current_mode, "component": ctx.wait_redis_dependency(lambda s: s == "up")})
        ctx.stop_service("redis")
        fake_reset("primary", "all")
        started = time.time()
        fail_open = gateway_call("GET", "/api/rate-key/echo?case=fail-open", key_a, timeout=10)
        fail_open_log = wait_access_log(ctx.project, started, trace_of(fail_open)) or {}
        degraded_component = ctx.wait_redis_dependency(lambda s: s in ("degraded", "down"), timeout=20)
        readiness_down = gateway_health()
        rec.record(group, "redis_down_readiness", "Redis 停止后 readiness 组件状态",
                   {"http": readiness_down["status"],
                    "bodyStatus": (readiness_down.get("json") or {}).get("status"),
                    "component": degraded_component})
        rec.check(group, "redis_fail_open", "Redis 停止时限流按 FAIL_OPEN 放行且日志记录 degraded",
                  fail_open["status"] == 200
                  and fail_open_log.get("rateLimitOutcome") == "degraded"
                  and fail_open_log.get("rateLimitDimension") == "API_KEY"
                  and not (fail_open["headers"] or {}).get("x-ratelimit-limit"),
                  {"status": fail_open["status"],
                   "log": {k: fail_open_log.get(k) for k in
                           ("rateLimitOutcome", "rateLimitDimension", "rateLimitRemaining")},
                   "rateLimitHeader": (fail_open["headers"] or {}).get("x-ratelimit-limit")},
                  "200 allowed degraded, no rate-limit headers")
        plain_during_redis = gateway_call("GET", "/api/http/echo?case=redis-open", key_a, timeout=10)
        llm_during_redis = gateway_call("POST", "/v1/chat/completions", key_a,
                                        payload=chat_payload(16), timeout=10)
        primary_requests = fake_stats("primary").get("requests")
        rec.check(group, "redis_llm_fail_closed", "Redis 停止时 LLM 配额预扣 fail-closed 且普通 HTTP 不受影响",
                  plain_during_redis["status"] == 200 and llm_during_redis["status"] == 503
                  and error_code(llm_during_redis) in ("SERVICE_UNAVAILABLE", "INTERNAL_ERROR")
                  and primary_requests == 0,
                  {"plainStatus": plain_during_redis["status"],
                   "llmStatus": llm_during_redis["status"],
                   "llmCode": error_code(llm_during_redis),
                   "providerRequests": primary_requests},
                  {"plainStatus": 200, "llmStatus": 503, "providerRequests": 0})
        ctx.start_service("redis", wait_health=True)
        ctx.wait_redis_recovery(key_a, timeout=45)
        rate_after_recovery = [gateway_call("GET", f"/api/rate-key/echo?recovered={i}", key_a, timeout=10)
                               for i in range(8)]
        rec.check(group, "redis_recovery_no_restart", "Redis 恢复后限流重新生效且无需重启网关",
                  any(r["status"] == 200 for r in rate_after_recovery)
                  and any(r["status"] == 429 for r in rate_after_recovery),
                  {"statuses": [r["status"] for r in rate_after_recovery]}, "200 and 429 observed")
        fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5)
        llm_after_recovery = gateway_call("POST", "/v1/chat/completions", key_a,
                                          payload=chat_payload(16), timeout=15)
        rec.check(group, "redis_recovery_llm", "Redis 恢复后 LLM 配额预扣恢复正常",
                  llm_after_recovery["status"] == 200,
                  {"status": llm_after_recovery["status"]}, 200)

        # FAIL_CLOSED mode: recreate gateway with mode while Redis is up, then stop Redis.
        set_env_value(ctx.env_path, "DRILL_REDIS_FAILURE_MODE", "FAIL_CLOSED")
        ctx.recreate_gateway()
        ctx.stop_service("redis")
        started = time.time()
        fail_closed = gateway_call("GET", "/api/rate-key/echo?case=fail-closed", key_a, timeout=10)
        fail_closed_log = wait_access_log(ctx.project, started, trace_of(fail_closed)) or {}
        closed_component = ctx.wait_redis_dependency(lambda s: s in ("degraded", "down"), timeout=20)
        closed_plain = gateway_call("GET", "/api/http/echo?case=redis-closed", key_a, timeout=10)
        excluded_llm = gateway_call("POST", "/v1/chat/completions", key_a,
                                    payload=chat_payload(16), timeout=10)
        rec.check(group, "redis_fail_closed", "FAIL_CLOSED 下限流返回 503 RATE_LIMIT_UNAVAILABLE，普通 HTTP 仍可用",
                  fail_closed["status"] == 503
                  and error_code(fail_closed) == "RATE_LIMIT_UNAVAILABLE"
                  and fail_closed_log.get("rateLimitOutcome") == "degraded"
                  and fail_closed_log.get("rateLimitDimension") == "API_KEY"
                  and fail_closed_log.get("upstreamAttempts") == "0"
                  and closed_plain["status"] == 200 and excluded_llm["status"] == 503,
                  {"rateStatus": fail_closed["status"], "rateCode": error_code(fail_closed),
                   "log": {k: fail_closed_log.get(k) for k in
                           ("rateLimitOutcome", "rateLimitDimension", "errorCode", "upstreamAttempts")},
                   "plainStatus": closed_plain["status"], "llmStatus": excluded_llm["status"],
                   "component": closed_component},
                  {"rate": "503 RATE_LIMIT_UNAVAILABLE", "plain": 200, "llm": 503})
        ctx.start_service("redis", wait_health=True)
        ctx.wait_redis_recovery(key_a, timeout=45)
        closed_recovery = [gateway_call("GET", f"/api/rate-key/echo?closed-recovered={i}", key_a, timeout=10)
                           for i in range(8)]
        rec.check(group, "redis_fail_closed_recovery", "FAIL_CLOSED 下 Redis 恢复后限流再次生效",
                  any(r["status"] == 200 for r in closed_recovery)
                  and any(r["status"] == 429 for r in closed_recovery),
                  {"statuses": [r["status"] for r in closed_recovery]}, "200 and 429 observed")
        set_env_value(ctx.env_path, "DRILL_REDIS_FAILURE_MODE", "FAIL_OPEN")
        ctx.recreate_gateway()
        rec.record(group, "gateway_recreated_fail_open", "恢复 FAIL_OPEN 并重建网关",
                   {"snapshotSourceRevision": gateway_snapshot().get("sourceRevision"),
                    "ready": gateway_health()["status"]})
        allowed_after = gateway_call("GET", "/api/http/echo?case=fail-open-restored", key_a, timeout=10)
        rec.check(group, "fail_open_restored", "恢复 FAIL_OPEN 后普通流量与限流路由正常",
                  allowed_after["status"] == 200 and gateway_call(
                      "GET", "/api/rate-key/echo?open-restored", key_a, timeout=10)["status"] in (200, 429),
                  {"plainStatus": allowed_after["status"]}, "plain 200")

        # Nacos stop: cached snapshot/directory continue serving; components degrade; recovery sync.
        snapshot_before_nacos = gateway_snapshot()
        ctx.stop_service("nacos")
        nacos_components_down = ctx.wait_nacos_dependency(lambda s: s in ("degraded", "down"), timeout=60)
        readiness_during_nacos = gateway_health()
        rec.record(group, "nacos_readiness", "Nacos 停止后 readiness HTTP 与组件详情",
                   {"http": readiness_during_nacos["status"],
                    "bodyStatus": (readiness_during_nacos.get("json") or {}).get("status"),
                    "reason": (readiness_during_nacos.get("json") or {}).get("reason"),
                    "components": nacos_components_down})
        started = time.time()
        http_cached = gateway_call("GET", "/api/http/echo?case=nacos-down", key_a, timeout=10)
        dubbo_cached = gateway_call("POST", "/api/dubbo/echo", key_a, payload=["nacos-down"], timeout=10)
        snapshot_during = gateway_snapshot()
        rec.check(group, "nacos_stop_cached_service", "Nacos 停止后旧快照和目录继续服务且配置快照不变",
                  http_cached["status"] == 200 and dubbo_cached["status"] == 200
                  and snapshot_during.get("sourceRevision") == snapshot_before_nacos.get("sourceRevision")
                  and snapshot_during.get("configVersion") == snapshot_before_nacos.get("configVersion"),
                  {"httpStatus": http_cached["status"], "dubboStatus": dubbo_cached["status"],
                   "snapshotBefore": {"configVersion": snapshot_before_nacos.get("configVersion"),
                                      "sourceRevision": snapshot_before_nacos.get("sourceRevision")},
                   "snapshotDuring": {"configVersion": snapshot_during.get("configVersion"),
                                      "sourceRevision": snapshot_during.get("sourceRevision")}},
                  "HTTP/Dubbo 200, snapshot unchanged")
        ctx.start_service("nacos", wait_health=True, timeout=240)
        ctx.nacos.login()

        # Recovery window starts when Nacos itself is healthy and both target SDK
        # services are queryable with their complete registrations again.
        def nacos_target_instances_ready() -> Optional[Dict[str, List[Dict[str, Any]]]]:
            found: Dict[str, List[Dict[str, Any]]] = {}
            for service in ("demo-provider", "demo-dubbo-provider"):
                items = ctx.nacos.list_instances(service, "DEFAULT_GROUP", ctx.namespace)
                healthy = [
                    item for item in items
                    if item.get("healthy") is True and item.get("enabled") is True
                    and str((item.get("metadata") or {}).get("argusgate.service.version")) in ("v1", "v2")
                ]
                if len(healthy) != 2 or {
                    str((item.get("metadata") or {}).get("argusgate.service.version"))
                    for item in healthy
                } != {"v1", "v2"}:
                    return None
                found[service] = items
            return found

        await_nacos_ready = wait_until(
            "Nacos target registrations for demo-provider and demo-dubbo-provider after restart",
            nacos_target_instances_ready,
            timeout=90,
            interval=0.2,
        )
        recovery_anchor = time.monotonic()
        recovery_anchor_wall = time.time()
        rec.record(group, "nacos_instances_after_restart", "Nacos 重启后实例目录",
                   {"count": len(await_nacos_ready["demo-provider"]),
                    "dubboCount": len(await_nacos_ready["demo-dubbo-provider"])})

        gauges_after_nacos: Dict[str, float] = {"demo-provider": 0.0, "demo-dubbo-provider": 0.0}
        recovery_http: Dict[str, Any] = {"status": None, "error": "not_attempted"}
        recovery_dubbo: Dict[str, Any] = {"status": None, "error": "not_attempted"}
        recovery_gray: Dict[str, Dict[str, Any]] = {}
        recovery_probe_started = time.time()
        recovered_at: Optional[float] = None
        while True:
            metrics_text = gateway_metrics_text()
            gauges_after_nacos = {
                service: metric_value(metrics_text, "argusgate_service_instances",
                                      {"service": service, "state": "available"})
                for service in ("demo-provider", "demo-dubbo-provider")
            }
            if all(int(round(value)) == 2 for value in gauges_after_nacos.values()):
                recovery_probe_started = time.time()
                recovery_http = gateway_call("GET", "/api/http/echo?case=nacos-recovery",
                                             key_a, timeout=5)
                recovery_dubbo = gateway_call("POST", "/api/dubbo/echo", key_a,
                                              payload=["nacos-recovery"], timeout=5)
                if recovery_http["status"] == 200 and recovery_dubbo["status"] == 200:
                    recovery_gray = {
                        "httpA": gateway_call("GET", "/api/gray/echo?case=nacos-recovery-a",
                                              key_a, timeout=5),
                        "httpB": gateway_call("GET", "/api/gray/echo?case=nacos-recovery-b",
                                              key_b, timeout=5),
                        "dubboA": gateway_call("POST", "/api/dubbo/echo", key_a,
                                               payload=["nacos-recovery-g-a"], timeout=5),
                        "dubboB": gateway_call("POST", "/api/dubbo/echo", key_b,
                                               payload=["nacos-recovery-g-b"], timeout=5),
                    }
                    if all(response["status"] == 200 for response in recovery_gray.values()):
                        recovered_at = time.monotonic()
                        break
            if time.monotonic() - recovery_anchor >= 60.0:
                break
            time.sleep(0.25)
        recovery_elapsed_ms = round(
            ((recovered_at if recovered_at is not None else time.monotonic()) - recovery_anchor) * 1000.0, 1
        )
        within_window = recovered_at is not None and recovery_elapsed_ms <= 30000.0
        rec.check(group, "nacos_discovery_recovery",
                  "Nacos 恢复后 30 秒内网关目录与 HTTP/Dubbo/灰度路由恢复",
                  within_window,
                  {"recoveryElapsedMs": recovery_elapsed_ms,
                   "windowLimitMs": 30000,
                   "scriptWaitLimitMs": 60000,
                   "recovered": recovered_at is not None,
                   "withinWindow": within_window,
                   "gauge": gauges_after_nacos,
                   "httpStatus": recovery_http.get("status"),
                   "httpError": recovery_http.get("error"),
                   "httpErrorCode": error_code(recovery_http),
                   "dubboStatus": recovery_dubbo.get("status"),
                   "dubboError": recovery_dubbo.get("error"),
                   "dubboErrorCode": error_code(recovery_dubbo),
                   "grayStatuses": {name: response.get("status")
                                    for name, response in recovery_gray.items()}},
                  {"recoveryElapsedMs": "<= 30000",
                   "gauge": {"demo-provider": 2, "demo-dubbo-provider": 2},
                   "httpStatus": 200, "dubboStatus": 200,
                   "grayStatuses": {"httpA": 200, "httpB": 200, "dubboA": 200, "dubboB": 200}})
        if recovered_at is not None:
            gray_logs = {
                name: wait_access_log(ctx.project, recovery_probe_started, trace_of(response), timeout=5) or {}
                for name, response in recovery_gray.items()
            }
            gray_ok = (
                gray_logs["httpA"].get("grayVersion") == "v2"
                and gray_logs["httpA"].get("grayFallback") == "false"
                and "172.28.0.22#8082#" in str(gray_logs["httpA"].get("upstreamInstance", ""))
                and gray_logs["httpB"].get("grayVersion") == "v1"
                and gray_logs["httpB"].get("grayFallback") == "false"
                and "172.28.0.21#8082#" in str(gray_logs["httpB"].get("upstreamInstance", ""))
                and gray_logs["dubboA"].get("grayVersion") == "v2"
                and "172.28.0.22#20880#" in str(gray_logs["dubboA"].get("upstreamInstance", ""))
                and gray_logs["dubboB"].get("grayVersion") == "v1"
                and "172.28.0.21#20880#" in str(gray_logs["dubboB"].get("upstreamInstance", ""))
            )
            rec.check(group, "nacos_discovery_recovery_gray",
                      "Nacos 恢复后灰度 HTTP 与 Dubbo 版本过滤仍正确",
                      gray_ok,
                      {name: {k: log.get(k) for k in ("status", "grayVersion", "grayFallback",
                                                      "upstreamInstance", "errorCode")}
                       for name, log in gray_logs.items()},
                      {"httpA": "v2/.22", "httpB": "v1/.21",
                       "dubboA": "v2/.22", "dubboB": "v1/.21"})
            try:
                recovered_components = ctx.wait_nacos_dependency(lambda s: s == "up", timeout=10)
            except DrillError:
                recovered_components = []
            rec.check(group, "nacos_discovery_dependency_recovery",
                      "Nacos 恢复且目录同步后 discovery 依赖状态恢复 up",
                      bool(recovered_components) and all(
                          component.get("state") == "up" for component in recovered_components),
                      {"components": recovered_components}, "nacos discovery state up")

        confirmed_now = ctx.confirmed_id()
        current_text, _, current_config = ctx.read_content(confirmed_now)
        sync_config = clone_config(current_config)
        route_in(sync_config, "chat")["llm"]["models"][0]["quota"]["token-limit"] = 100001
        sync_pub = ctx.publish_config(sync_config, "014A verify sync after Nacos restart", timeout=90)
        wait_nacos_content(ctx.nacos, ctx.namespace, sync_pub["text"], timeout=45)
        rec.check(group, "nacos_recovery_sync", "Nacos 恢复后配置发布同步重新生效",
                  sync_pub["gatewaySourceRevision"] == sync_pub["sha256"][:12],
                  {"versionId": sync_pub["versionId"],
                   "gatewaySourceRevision": sync_pub["gatewaySourceRevision"],
                   "expected": sync_pub["sha256"][:12]},
                  {"gatewaySourceRevision": sync_pub["sha256"][:12]})

        # Center stop: gateway continues with current Nacos snapshot.
        snap_before_center = gateway_snapshot()
        ctx.stop_service("gateway-center")
        gateway_still = gateway_call("GET", "/api/http/echo?case=center-down", key_a, timeout=10)
        snap_during_center = gateway_snapshot()
        rec.check(group, "center_stop", "中心停止时网关继续使用当前配置服务",
                  gateway_still["status"] == 200
                  and snap_during_center.get("sourceRevision") == snap_before_center.get("sourceRevision")
                  and snap_during_center.get("configVersion") == snap_before_center.get("configVersion"),
                  {"httpStatus": gateway_still["status"],
                   "snapshotSourceRevision": snap_during_center.get("sourceRevision")},
                  "200, snapshot unchanged")
        ctx.start_service("gateway-center", wait_health=True, timeout=180)
        wait_until("center readiness after restart",
                   lambda: http_json("GET", CENTER_URL + "/actuator/health/readiness", timeout=5)["status"] == 200,
                   timeout=60, interval=1.0)
        publication_after_center = ctx.center.publication()
        rec.check(group, "center_recovery", "中心恢复后发布状态可读",
                  publication_after_center.get("confirmedVersion") is not None
                  and gateway_call("GET", "/api/http/echo?case=center-recovered", key_a, timeout=10)["status"] == 200,
                  {"stateRevision": publication_after_center.get("stateRevision"),
                   "confirmedVersion": (publication_after_center.get("confirmedVersion") or {}).get("versionId")},
                  "publication readable and HTTP 200")

        # Primary provider stopped: connection failure failover to fallback once.
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        ctx.stop_service("fake-llm-primary")
        started = time.time()
        provider_down = gateway_call("POST", "/v1/chat/completions", key_a,
                                     payload=chat_payload(16), timeout=15)
        p_fallback = model_stats(fake_stats("fallback"), "model-b")
        rec.check(group, "primary_provider_stop", "primary provider 停止后切换 fallback 且只生成一次",
                  provider_down["status"] == 200
                  and (provider_down["headers"] or {}).get("x-argusgate-deployment") == "fallback"
                  and p_fallback.get("requests") == 1 and p_fallback.get("completed") == 1,
                  {"status": provider_down["status"],
                   "deployment": (provider_down["headers"] or {}).get("x-argusgate-deployment"),
                   "fallback": p_fallback},
                  {"status": 200, "deployment": "fallback", "fallbackRequests": 1})
        expect_log(rec, group, "primary_provider_stop_log", "primary 连接失败切换日志",
                   ctx.project, started, trace_of(provider_down),
                   {"status": "200", "llmDeployment": "fallback", "failover": "true",
                    "costMicrounits": "6", "quotaResult": "settled"},
                   quota_result_allowed=("reserved", "settled"))
        failover_rows = metric_matching(gateway_metrics_text(), "argusgate_llm_failover_total", "connect")
        rec.check(group, "primary_provider_stop_metric", "failover 指标记录 connect 原因",
                  bool(failover_rows), failover_rows, "reason=connect counter")
        ctx.start_service("fake-llm-primary", wait_health=False)
        wait_until("primary provider stats after restart",
                   lambda: request("GET", fake_url("primary") + "/_drill/stats", timeout=3)["status"] == 200,
                   timeout=30, interval=0.5)
        fake_reset("primary", "all")
        fake_reset("fallback", "all")
        fake_state("primary", status=200, prompt_tokens=10, completion_tokens=5)
        fake_state("fallback", status=200, prompt_tokens=10, completion_tokens=5)
        warm_primary = False
        warm_status = None
        warm_deployment = None
        warm_started = time.monotonic()
        while time.monotonic() - warm_started < 20.0:
            warm = gateway_call("POST", "/v1/chat/completions", key_a,
                                payload=chat_payload(16), timeout=15)
            warm_status = warm["status"]
            warm_deployment = (warm["headers"] or {}).get("x-argusgate-deployment")
            if warm_status == 200 and warm_deployment == "primary":
                warm_primary = True
                break
            time.sleep(0.5)
        warm_wait_ms = round((time.monotonic() - warm_started) * 1000.0, 1)
        rec.check(group, "primary_provider_restart_reachable", "primary provider 重启后网关可重新直连成功",
                  warm_primary,
                  {"status": warm_status, "deployment": warm_deployment,
                   "waitMs": warm_wait_ms},
                  {"status": 200, "deployment": "primary", "recoveredWithinMs": "<= 20000"})
        fake_reset("primary", "all")
        fake_reset("fallback", "all")

        # Both providers fail: unified error, conservative settlement, no third attempt.
        fake_state("primary", status=503)
        fake_state("fallback", status=503)
        fake_reset("primary", "stats")
        fake_reset("fallback", "stats")
        conservative_before = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                           {"result": "conservative"})
        quota_before = metric_value(gateway_metrics_text(), "argusgate_llm_quota_total")
        quota_errors_before = metric_value(gateway_metrics_text(), "argusgate_llm_quota_errors_total")
        started = time.time()
        both_fail = gateway_call("POST", "/v1/chat/completions", key_a,
                                 payload=chat_payload(16), timeout=15)
        p_both = model_stats(fake_stats("primary"), "model-a")
        f_both = model_stats(fake_stats("fallback"), "model-b")
        conservative_after = metric_value(gateway_metrics_text(), "argusgate_llm_accounting_total",
                                          {"result": "conservative"})
        quota_after = metric_value(gateway_metrics_text(), "argusgate_llm_quota_total")
        quota_errors_after = metric_value(gateway_metrics_text(), "argusgate_llm_quota_errors_total")
        rec.check(group, "both_providers_fail", "fallback 也失败时返回统一错误、无第三次尝试且配额保守结算",
                  both_fail["status"] == 503 and error_code(both_fail) == "SERVICE_UNAVAILABLE"
                  and p_both.get("requests") == 1 and f_both.get("requests") == 1
                  and conservative_after >= conservative_before + 1
                  and quota_after >= quota_before + 1
                  and quota_errors_after == quota_errors_before,
                  {"status": both_fail["status"], "code": error_code(both_fail),
                   "primary": p_both, "fallback": f_both,
                   "conservativeDelta": conservative_after - conservative_before,
                   "quotaTotalDelta": quota_after - quota_before,
                   "quotaErrorsDelta": quota_errors_after - quota_errors_before},
                  {"status": 503, "primaryRequests": 1, "fallbackRequests": 1,
                   "conservativeDelta >= 1": True, "quotaTotalDelta >= 1": True,
                   "quotaErrorsDelta": 0})
        both_log = wait_access_log(ctx.project, started, trace_of(both_fail)) or {}
        rec.record(group, "both_providers_fail_log", "双侧失败日志字段",
                   {k: both_log.get(k) for k in
                    ("status", "errorCode", "llmDeployment", "failover", "streamResult",
                     "usage_unknown", "conservative", "quotaResult", "costMicrounits",
                     "promptTokens", "completionTokens")})
        fake_reset("primary", "all")
        fake_reset("fallback", "all")

        # Graceful gateway shutdown: readiness observations, in-flight bound, timeout cancellation.
        drain_warm = gateway_call("POST", "/api/dubbo/drain", key_a, payload=[1], timeout=10)
        rec.check(group, "drain_route_warm", "优雅关闭前 Dubbo drain 路由已预热",
                  drain_warm["status"] == 200,
                  {"status": drain_warm["status"], "body": truncate(drain_warm.get("text", ""), 100)},
                  200)
        drain_long: Dict[str, Any] = {}
        drain_short: Dict[str, Any] = {}
        start_both = time.perf_counter()

        def call_long() -> None:
            drain_long["response"] = gateway_call("POST", "/api/dubbo/drain", key_a,
                                                  payload=[15000], timeout=20,
                                                  headers={"X-Trace-Id": "drill-drain-long-014"})
            drain_long["elapsedMs"] = round((time.perf_counter() - start_both) * 1000.0, 1)

        def call_short() -> None:
            drain_short["response"] = gateway_call("POST", "/api/dubbo/drain", key_a,
                                                   payload=[1500], timeout=20,
                                                   headers={"X-Trace-Id": "drill-drain-short-014"})
            drain_short["elapsedMs"] = round((time.perf_counter() - start_both) * 1000.0, 1)

        long_thread = threading.Thread(target=call_long, name="drain-long", daemon=True)
        short_thread = threading.Thread(target=call_short, name="drain-short", daemon=True)
        long_thread.start()
        short_thread.start()
        time.sleep(0.35)
        cid = container_id(ctx.project, "gateway-core")
        if not cid:
            raise DrillError("gateway-core container not found for graceful shutdown")
        term_at = time.perf_counter()
        docker(["kill", "-s", "TERM", cid], timeout=15)
        observations: List[Dict[str, Any]] = []
        error_streak = 0
        while time.perf_counter() - term_at < 11.0:
            elapsed_ms = round((time.perf_counter() - term_at) * 1000.0, 1)
            try:
                probe = request(
                    "GET",
                    MANAGEMENT_URL + "/actuator/health/readiness",
                    timeout=0.25,
                )
                body = probe.get("json") if isinstance(probe.get("json"), dict) else {}
                observations.append({
                    "elapsedMs": elapsed_ms,
                    "status": probe["status"],
                    "bodyStatus": body.get("status"),
                    "reason": body.get("reason"),
                    "error": probe.get("error"),
                })
                if probe.get("error"):
                    error_streak += 1
                else:
                    error_streak = 0
                if error_streak >= 5:
                    break
            except Exception as exc:
                observations.append({"elapsedMs": elapsed_ms, "error": type(exc).__name__})
                error_streak += 1
                if error_streak >= 5:
                    break
            time.sleep(0.08)
        long_thread.join(timeout=14)
        short_thread.join(timeout=4)
        exit_deadline = time.perf_counter() + 12
        stopped = False
        while time.perf_counter() < exit_deadline:
            state = container_status(cid)
            if state in ("exited", "dead"):
                stopped = True
                break
            time.sleep(0.2)
        exit_ms = round((time.perf_counter() - term_at) * 1000.0, 1)
        long_response = drain_long.get("response") or {"status": None, "error": "not_finished"}
        short_response = drain_short.get("response") or {"status": None, "error": "not_finished"}
        long_closed_without_response = (
            long_response.get("status") is None
            and long_response.get("error") not in (None, "not_finished")
            and long_response.get("body_bytes") == 0
        )
        rec.check(group, "graceful_shutdown_inflight",
                  "优雅关闭期间在途短请求完成，超时请求直接断连且有界退出",
                  stopped and short_response.get("status") == 200
                  and long_closed_without_response
                  and 8500 <= exit_ms <= 15000,
                  {"short": {"status": short_response.get("status"),
                             "elapsedMs": drain_short.get("elapsedMs")},
                   "long": {"status": long_response.get("status"),
                            "error": long_response.get("error"),
                            "bodyBytes": long_response.get("body_bytes")},
                   "containerStopped": stopped, "exitMs": exit_ms},
                  {"short": 200, "long": "connection closed without HTTP response",
                   "exitMs": "8.5-15s"})
        degraded_observed = any(
            obs.get("status") == 503 or obs.get("bodyStatus") == "DOWN"
            or obs.get("reason") == "shutting_down"
            for obs in observations
        )
        rec.check(group, "graceful_shutdown_readiness", "优雅关闭期间 readiness 先降级再退出",
                  degraded_observed and any(obs.get("error") for obs in observations),
                  {"observations": observations[:20]},
                  "degraded readiness observed before connection refused")
        rec.record(group, "graceful_shutdown_timeline", "优雅关闭 readiness 观测时间线",
                   {"termAtMs": round((term_at - start_both) * 1000.0, 1),
                    "exitMs": exit_ms,
                    "observations": observations[:30]})
        # Access logs are persisted on the stopped container filesystem; collect after exit.
        short_trace = trace_of(short_response) or "drill-drain-short-014"
        long_trace = trace_of(long_response) or "drill-drain-long-014"
        started_window = start_both
        time.sleep(0.5)
        long_log = wait_access_log(ctx.project, started_window, long_trace, timeout=5) or {}
        short_log = wait_access_log(ctx.project, started_window, short_trace, timeout=5) or {}
        rec.record(group, "graceful_shutdown_logs", "优雅关闭请求日志（容器停止后读取）",
                   {"short": {k: short_log.get(k) for k in
                              ("status", "streamResult", "errorCode", "outcome")},
                    "long": {k: long_log.get(k) for k in
                             ("status", "streamResult", "errorCode", "outcome", "durationMs")}})
        if short_trace:
            rec.check(group, "graceful_shutdown_short_log", "在途短请求日志 status=200 outcome=success",
                      short_log.get("status") == "200" and short_log.get("outcome") == "success",
                      {k: short_log.get(k) for k in ("status", "durationMs", "errorCode", "outcome")},
                      {"status": "200", "outcome": "success"})
        long_cancelled_log = (
            bool(long_log)
            and long_log.get("status") == "499"
            and long_log.get("errorCode") == "-"
            and long_log.get("outcome") == "shutdown_cancelled"
        )
        rec.check(group, "graceful_shutdown_long_cancel_log",
                  "超时取消的在途请求日志 status=499 outcome=shutdown_cancelled",
                  long_cancelled_log,
                  {"found": bool(long_log),
                   "fields": {k: long_log.get(k) for k in
                              ("status", "errorCode", "outcome", "durationMs",
                               "routeId", "upstreamAttempts")}},
                  {"status": "499", "errorCode": "-", "outcome": "shutdown_cancelled"})
        ctx.compose(["up", "-d", "gateway-core"], timeout=180)
        wait_service(ctx.project, "gateway-core", timeout=180)
        wait_gateway_ready(timeout=120)
        wait_dependencies_ready(timeout=60)
        wait_gateway_revision(ctx, sync_pub["sha256"][:12], timeout=60)
        rec.check(group, "graceful_shutdown_restart", "优雅关闭后重新启动网关并加载当前配置",
                  gateway_call("GET", "/api/http/echo?case=after-restart", key_a, timeout=10)["status"] == 200
                  and gateway_call("POST", "/api/dubbo/echo", key_a, payload=["after-restart"], timeout=10)["status"] == 200
                  and gateway_snapshot().get("sourceRevision") == sync_pub["sha256"][:12],
                  {"snapshotSourceRevision": gateway_snapshot().get("sourceRevision")},
                  {"sourceRevision": sync_pub["sha256"][:12]})
    except Exception as exc:
        rec.fail(group, "fault_matrix_error", exc)
    finally:
        for service in ("demo-provider-a", "demo-provider-b", "redis", "nacos",
                        "gateway-center", "gateway-core", "fake-llm-primary"):
            try:
                ctx.start_service(service, wait_health=False)
            except Exception:
                pass
        try:
            ctx.wait_redis_dependency(lambda s: s == "up", timeout=30)
            ctx.wait_nacos_dependency(lambda s: s == "up", timeout=60)
            wait_gateway_ready(timeout=60)
            fake_reset("primary", "all")
            fake_reset("fallback", "all")
        except Exception:
            pass


def group_followup(ctx: VerifyContext) -> None:
    """014.1.1 targeted rechecks: PostgreSQL 503 mapping and discovery recovery edges."""
    group = "followup"
    rec = ctx.rec
    key_a = ctx.secrets["api_key_a"]
    try:
        ctx.ensure_base()
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=30)
        ctx.wait_service_instance_gauge("demo-dubbo-provider", 2, timeout=30)

        # PostgreSQL outage: narrowed handler still maps connection failure to safe 503.
        versions_before = ctx.center.versions(page=0, size=100)
        audit_before = ctx.center.audit(page=0, size=100)
        confirmed_before_pg = ctx.confirmed_id()
        ctx.stop_service("postgres")
        pg_write_started = time.time()
        gateway_during_pg = gateway_call("GET", "/api/http/echo?case=followup-postgres-down",
                                         key_a, timeout=10)
        rec.check("config_center", "postgres_down_gateway",
                  "PostgreSQL 停止时已有网关流量不受影响",
                  gateway_during_pg["status"] == 200,
                  {"status": gateway_during_pg["status"],
                   "elapsedMs": gateway_during_pg["elapsed_ms"]}, 200)
        center_pg = CenterClient(ctx.secrets["admin_token"], timeout=45.0)
        write_attempt = center_pg.create_draft(
            clone_config(ctx.base_config), "014.1.1 postgres outage expected failure")
        rec.check("config_center", "postgres_write_failure",
                  "PostgreSQL 停止时中心写入失败且返回安全错误",
                  write_attempt["status"] == 503
                  and error_code(write_attempt) == "INFRASTRUCTURE_UNAVAILABLE",
                  {"status": write_attempt["status"], "code": error_code(write_attempt),
                   "error": write_attempt.get("error"),
                   "elapsedMs": write_attempt["elapsed_ms"],
                   "body": truncate(redact(write_attempt.get("text") or ""), 300)},
                  "503 INFRASTRUCTURE_UNAVAILABLE")
        rendered_error = write_attempt.get("text") or ""
        safe_failure = (
            write_attempt["status"] == 503
            and error_code(write_attempt) == "INFRASTRUCTURE_UNAVAILABLE"
            and ctx.env["ARGUSGATE_CENTER_DB_PASSWORD"] not in rendered_error
            and "Exception" not in rendered_error
            and "at com." not in rendered_error
        )
        rec.check("config_center", "postgres_write_safe_failure",
                  "PostgreSQL 停止时中心写失败响应安全且不含连接/异常细节",
                  safe_failure,
                  {"status": write_attempt["status"], "code": error_code(write_attempt),
                   "body": truncate(redact(rendered_error), 300)},
                  "503 INFRASTRUCTURE_UNAVAILABLE safe body, no credentials or stack")
        rec.record("config_center", "postgres_write_timing", "PostgreSQL 故障写入失败耗时",
                   {"elapsedMs": round((time.time() - pg_write_started) * 1000.0, 1)})
        ctx.start_service("postgres", wait_health=True)
        wait_until("center API after PostgreSQL restart",
                   lambda: isinstance(ctx.center.versions(page=0, size=5).get("total"), int),
                   timeout=60, interval=1.0)
        versions_after = ctx.center.versions(page=0, size=100)
        audit_after = ctx.center.audit(page=0, size=100)
        rec.check("config_center", "postgres_recovery",
                  "PostgreSQL 重启后版本、审计和发布状态仍可读且一致",
                  versions_after.get("total") == versions_before.get("total")
                  and audit_after.get("total") == audit_before.get("total")
                  and ctx.confirmed_id() == confirmed_before_pg,
                  {"versionsBefore": versions_before.get("total"),
                   "versionsAfter": versions_after.get("total"),
                   "auditBefore": audit_before.get("total"),
                   "auditAfter": audit_after.get("total"),
                   "confirmedBefore": confirmed_before_pg,
                   "confirmedAfter": ctx.confirmed_id()},
                  "counts and confirmed version unchanged")

        # Nacos restart with providers alive: directory recovers inside the 30s window.
        snapshot_before_nacos = gateway_snapshot()
        ctx.stop_service("nacos")
        ctx.wait_nacos_dependency(lambda s: s in ("degraded", "down"), timeout=60)
        readiness_during_nacos = gateway_health()
        http_cached = gateway_call("GET", "/api/http/echo?case=followup-nacos-down", key_a, timeout=10)
        snapshot_during = gateway_snapshot()
        rec.check("fault_matrix", "nacos_stop_cached_service",
                  "Nacos 停止后旧快照和目录继续服务且配置快照不变",
                  http_cached["status"] == 200
                  and snapshot_during.get("sourceRevision") == snapshot_before_nacos.get("sourceRevision")
                  and snapshot_during.get("configVersion") == snapshot_before_nacos.get("configVersion"),
                  {"httpStatus": http_cached["status"],
                   "http": readiness_during_nacos["status"],
                   "snapshotBefore": {"configVersion": snapshot_before_nacos.get("configVersion"),
                                      "sourceRevision": snapshot_before_nacos.get("sourceRevision")},
                   "snapshotDuring": {"configVersion": snapshot_during.get("configVersion"),
                                      "sourceRevision": snapshot_during.get("sourceRevision")}},
                  "HTTP 200, snapshot unchanged")
        ctx.start_service("nacos", wait_health=True, timeout=240)
        ctx.nacos.login()

        def nacos_target_instances_ready() -> Optional[Dict[str, List[Dict[str, Any]]]]:
            found: Dict[str, List[Dict[str, Any]]] = {}
            for service in ("demo-provider", "demo-dubbo-provider"):
                items = ctx.nacos.list_instances(service, "DEFAULT_GROUP", ctx.namespace)
                healthy = [
                    item for item in items
                    if item.get("healthy") is True and item.get("enabled") is True
                    and str((item.get("metadata") or {}).get("argusgate.service.version")) in ("v1", "v2")
                ]
                if len(healthy) != 2 or {
                    str((item.get("metadata") or {}).get("argusgate.service.version"))
                    for item in healthy
                } != {"v1", "v2"}:
                    return None
                found[service] = items
            return found

        wait_until("Nacos target registrations after restart",
                   nacos_target_instances_ready, timeout=90, interval=0.2)
        recovery_anchor = time.monotonic()
        gauges_after_nacos: Dict[str, float] = {"demo-provider": 0.0, "demo-dubbo-provider": 0.0}
        recovery_http: Dict[str, Any] = {"status": None, "error": "not_attempted"}
        recovery_dubbo: Dict[str, Any] = {"status": None, "error": "not_attempted"}
        recovered_at: Optional[float] = None
        while True:
            metrics_text = gateway_metrics_text()
            gauges_after_nacos = {
                service: metric_value(metrics_text, "argusgate_service_instances",
                                      {"service": service, "state": "available"})
                for service in ("demo-provider", "demo-dubbo-provider")
            }
            if all(int(round(value)) == 2 for value in gauges_after_nacos.values()):
                recovery_http = gateway_call("GET", "/api/http/echo?case=followup-nacos-recovery",
                                             key_a, timeout=5)
                recovery_dubbo = gateway_call("POST", "/api/dubbo/echo", key_a,
                                              payload=["followup-nacos-recovery"], timeout=5)
                if recovery_http["status"] == 200 and recovery_dubbo["status"] == 200:
                    recovered_at = time.monotonic()
                    break
            if time.monotonic() - recovery_anchor >= 60.0:
                break
            time.sleep(0.25)
        recovery_elapsed_ms = round(
            ((recovered_at if recovered_at is not None else time.monotonic()) - recovery_anchor) * 1000.0, 1)
        within_window = recovered_at is not None and recovery_elapsed_ms <= 30000.0
        rec.check("fault_matrix", "nacos_discovery_recovery",
                  "Nacos 恢复后 30 秒内网关目录与 HTTP/Dubbo 路由恢复",
                  within_window,
                  {"recoveryElapsedMs": recovery_elapsed_ms,
                   "windowLimitMs": 30000,
                   "recovered": recovered_at is not None,
                   "withinWindow": within_window,
                   "gauge": gauges_after_nacos,
                   "httpStatus": recovery_http.get("status"),
                   "httpError": recovery_http.get("error"),
                   "dubboStatus": recovery_dubbo.get("status"),
                   "dubboError": recovery_dubbo.get("error")},
                  {"recoveryElapsedMs": "<= 30000",
                   "gauge": {"demo-provider": 2, "demo-dubbo-provider": 2},
                   "httpStatus": 200, "dubboStatus": 200})
        if recovered_at is not None:
            try:
                recovered_components = ctx.wait_nacos_dependency(lambda s: s == "up", timeout=10)
            except DrillError:
                recovered_components = []
            rec.check("fault_matrix", "nacos_discovery_dependency_recovery",
                      "Nacos 恢复且目录同步后 discovery 依赖状态恢复 up",
                      bool(recovered_components) and all(
                          component.get("state") == "up" for component in recovered_components),
                      {"components": recovered_components}, "nacos discovery state up")

        # Nacos reconnect with providers stopped: confirmed empty clears recovery and reconcile.
        logs_started = time.time()
        ctx.stop_service("nacos")
        ctx.wait_nacos_dependency(lambda s: s in ("degraded", "down"), timeout=60)
        ctx.stop_service("demo-provider-a")
        ctx.stop_service("demo-provider-b")
        ctx.start_service("nacos", wait_health=True, timeout=240)
        ctx.nacos.login()

        def no_target_instances() -> bool:
            # A fresh Nacos restart may report an absent service with a non-200 console
            # response; both an empty list and an absent service mean no live instance.
            for service in ("demo-provider", "demo-dubbo-provider"):
                try:
                    if ctx.nacos.list_instances(service, "DEFAULT_GROUP", ctx.namespace):
                        return False
                except Exception:
                    continue
            return True

        wait_until("restarted Nacos has no demo instances", no_target_instances,
                   timeout=45, interval=0.5)
        empty_anchor = time.monotonic()

        def empty_directory_confirmed() -> bool:
            gate_logs = gateway_logs_since(ctx.project, logs_started)
            return (
                "discovery sync=recovered service=demo-provider instances=0" in gate_logs
                and "discovery sync=recovered service=demo-dubbo-provider instances=0" in gate_logs
            )

        wait_until("gateway confirmed empty directory recovery", empty_directory_confirmed,
                   timeout=120, interval=1.0)
        empty_elapsed_ms = round((time.monotonic() - empty_anchor) * 1000.0, 1)
        try:
            # NacosGatewayRuntime publishes the cached dependency state on its 1s monitor tick.
            ctx.wait_nacos_dependency(lambda s: s == "up", timeout=10)
        except DrillError:
            pass
        gate_logs = gateway_logs_since(ctx.project, logs_started)
        metrics_text = gateway_metrics_text()
        empty_gauges = {
            service: metric_value(metrics_text, "argusgate_service_instances",
                                  {"service": service, "state": "available"})
            for service in ("demo-provider", "demo-dubbo-provider")
        }
        readiness_empty = gateway_health()
        readiness_body = readiness_empty.get("json") if isinstance(readiness_empty.get("json"), dict) else {}
        components_empty = readiness_components()
        discovery_component = next(
            (component for component in components_empty
             if component.get("dependency") == "nacos_discovery"),
            {},
        )
        empty_confirmed = (
            all(int(round(value)) == 0 for value in empty_gauges.values())
            and readiness_empty["status"] == 200
            and readiness_body.get("status") == "UP"
            and discovery_component.get("state") == "up"
        )
        rec.check("fault_matrix", "nacos_reconnect_empty_confirmed",
                  "重连后实例不回来：确认空目录后 readiness 恢复、依赖状态 up",
                  empty_confirmed,
                  {"elapsedMs": empty_elapsed_ms,
                   "gauge": empty_gauges,
                   "readinessHttp": readiness_empty["status"],
                   "readinessStatus": readiness_body.get("status"),
                   "discoveryState": discovery_component.get("state"),
                   "deferredLogged": "discovery sync=deferred service=demo-provider" in gate_logs,
                   "recoveredLogsPresent":
                       "discovery sync=recovered service=demo-provider instances=0" in gate_logs
                       and "discovery sync=recovered service=demo-dubbo-provider instances=0" in gate_logs},
                  {"gauge": {"demo-provider": 0, "demo-dubbo-provider": 0},
                   "readinessHttp": 200, "readinessStatus": "UP", "discoveryState": "up"})

        time.sleep(2.0)
        components_before = readiness_components()
        discovery_before = next(
            (component for component in components_before
             if component.get("dependency") == "nacos_discovery"),
            {},
        )
        last_success_before = discovery_before.get("lastSuccess")
        logs_before = gateway_logs_since(ctx.project, logs_started)
        sync_lines_before = logs_before.count("discovery sync=")
        stable_samples: List[Optional[str]] = []
        last_success_changed = False
        window_seconds = 40.0
        deadline = time.monotonic() + window_seconds
        while time.monotonic() < deadline:
            time.sleep(5.0)
            current_components = readiness_components()
            current_discovery = next(
                (component for component in current_components
                 if component.get("dependency") == "nacos_discovery"),
                {},
            )
            sample = current_discovery.get("lastSuccess")
            stable_samples.append(sample)
            if sample != last_success_before:
                last_success_changed = True
        logs_after = gateway_logs_since(ctx.project, logs_started)
        sync_lines_after = logs_after.count("discovery sync=")
        readiness_after_window = gateway_health()
        reconcile_stopped = (
            last_success_before is not None
            and not last_success_changed
            and sync_lines_after == sync_lines_before
            and readiness_after_window["status"] == 200
        )
        rec.check("fault_matrix", "nacos_reconnect_reconcile_stopped",
                  "确认空目录后降级对账停止（lastSuccess 与同步日志不再变化）",
                  reconcile_stopped,
                  {"observedWindowSeconds": window_seconds,
                   "lastSuccessBefore": last_success_before,
                   "lastSuccessAfter": stable_samples[-1] if stable_samples else None,
                   "lastSuccessChanged": last_success_changed,
                   "syncLogLinesBefore": sync_lines_before,
                   "syncLogLinesAfter": sync_lines_after,
                   "readinessHttp": readiness_after_window["status"]},
                  {"lastSuccessChanged": False,
                   "syncLogLinesDelta": 0, "readinessHttp": 200})

        # Restoring providers proves the post-recovery registration path still works.
        restore_anchor = time.monotonic()
        ctx.start_service("demo-provider-a", wait_health=True)
        ctx.start_service("demo-provider-b", wait_health=True)
        wait_until("Nacos target registrations after providers restored",
                   nacos_target_instances_ready, timeout=60, interval=0.5)
        ctx.wait_service_instance_gauge("demo-provider", 2, timeout=60)
        ctx.wait_service_instance_gauge("demo-dubbo-provider", 2, timeout=60)
        readiness_restored = gateway_health()
        metrics_text = gateway_metrics_text()
        restored_gauges = {
            service: metric_value(metrics_text, "argusgate_service_instances",
                                  {"service": service, "state": "available"})
            for service in ("demo-provider", "demo-dubbo-provider")
        }
        rec.check("fault_matrix", "nacos_reconnect_registration_recovery",
                  "确认空目录后实例重新注册，目录恢复非空且 readiness 保持 UP",
                  all(int(round(value)) == 2 for value in restored_gauges.values())
                  and readiness_restored["status"] == 200,
                  {"elapsedMs": round((time.monotonic() - restore_anchor) * 1000.0, 1),
                   "gauge": restored_gauges,
                   "readinessHttp": readiness_restored["status"]},
                  {"gauge": {"demo-provider": 2, "demo-dubbo-provider": 2},
                   "readinessHttp": 200})
    except Exception as exc:
        rec.fail(group, "followup_error", exc)
    finally:
        for service in ("postgres", "demo-provider-a", "demo-provider-b", "nacos",
                        "gateway-core", "gateway-center"):
            try:
                ctx.start_service(service, wait_health=False)
            except Exception:
                pass
        try:
            wait_service(ctx.project, "gateway-core", timeout=120)
            wait_gateway_ready(timeout=120)
            wait_dependencies_ready(timeout=60)
            ctx.ensure_base()
        except Exception:
            pass


def run_verify(
    project: str,
    env_path: Path,
    secrets_path: Path,
    runtime_dir: Path,
) -> int:
    rec = Recorder(evidence_dir(runtime_dir) / "verify-results.json")
    context: Optional[VerifyContext] = None
    try:
        context = VerifyContext(project, env_path, secrets_path, runtime_dir, rec)
        selected = {name.strip() for name in os.environ.get("ARGUSGATE_VERIFY_GROUPS", "").split(",") if name.strip()}
        for group_fn in (
            group_startup,
            group_http_dubbo,
            group_rate_limit,
            group_config_center,
            group_gray,
            group_llm_nonstream,
            group_llm_sse,
            group_fault_matrix,
            group_followup,
        ):
            if selected and group_fn.__name__ not in selected and group_fn.__name__.removeprefix("group_") not in selected:
                continue
            out(f"[verify] starting {group_fn.__name__}")
            group_fn(context)
            rec.flush()
    except Exception as exc:
        rec.fail("verify", "fatal", exc)
    finally:
        if context is not None:
            try:
                # Restore flat env mode and base configuration at the end of the drill.
                set_env_value(context.env_path, "DRILL_REDIS_FAILURE_MODE", "FAIL_OPEN")
                for service in ALL_SERVICES:
                    try:
                        context.start_service(service, wait_health=False)
                    except Exception:
                        pass
                try:
                    wait_service(project, "gateway-core", timeout=120)
                    wait_gateway_ready(timeout=120)
                    wait_dependencies_ready(timeout=60)
                    context.ensure_base()
                    fake_reset("primary", "all")
                    fake_reset("fallback", "all")
                    rec.record("final", "restore", "演练结束恢复基础配置与默认 mock 状态",
                               {"gatewaySourceRevision": gateway_snapshot().get("sourceRevision"),
                                "basePrefix": context.base_prefix})
                except Exception as exc:
                    rec.check("final", "restore_base",
                              f"恢复基础配置或服务失败: {redact(str(exc))}", False,
                              {"error": type(exc).__name__}, "restored")
            except Exception as exc:
                rec.fail("final", "restore_error", exc)
        rec.flush()

    failed = [r for r in rec.results if not r["passed"]]
    summary = {
        "total": len(rec.results),
        "passed": len(rec.results) - len(failed),
        "failed": len(failed),
        "failedChecks": [f"{r['group']}.{r['check']}" for r in failed],
        "finishedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
    }
    write_json(evidence_dir(runtime_dir) / "verify-summary.json", summary)
    out(f"[verify] summary: {json.dumps(summary, ensure_ascii=False)}")
    return 0 if not failed else 1


if __name__ == "__main__":
    if len(sys.argv) != 6:
        raise SystemExit("usage: verify_core.py <project> <env> <secrets> <runtime-dir> <unused>")
    sys.exit(run_verify(sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3]), Path(sys.argv[4])))
