#!/usr/bin/env python3
"""014A/014B drill orchestration: prepare, verify, cleanup and env helpers."""
from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))

from drill_lib import (  # noqa: E402
    ALL_SERVICES,
    CENTER_URL,
    DRILL_VOLUMES,
    DEFAULT_PROJECT,
    DrillError,
    CenterClient,
    center_publish_config,
    compose,
    config_text,
    container_id,
    container_health,
    container_status,
    docker,
    evidence_dir,
    gateway_health,
    gateway_ready,
    http_json,
    init_env_files,
    load_secrets,
    md5_hex,
    prometheus_scalar,
    published_ports,
    read_env_file,
    readiness_components,
    redact,
    render_base_config,
    request,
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


def check_private_file(path: Path, label: str) -> None:
    mode = path.stat().st_mode & 0o777
    if mode & 0o077:
        raise DrillError(f"{label} permissions are {oct(mode)}; expected 0600 (no group/other access)")


def prepare_runtime(runtime_dir: Path) -> Path:
    runtime_dir.mkdir(parents=True, exist_ok=True)
    try:
        runtime_dir.chmod(0o700)
    except OSError:
        pass
    (runtime_dir / "logs").mkdir(parents=True, exist_ok=True)
    try:
        (runtime_dir / "logs").chmod(0o700)
    except OSError:
        pass
    return runtime_dir / "logs" / "compose.log"


def cmd_init_env(args: argparse.Namespace) -> int:
    env_path = Path(args.env_file).resolve()
    secrets_path = Path(args.secrets_file).resolve()
    result = init_env_files(env_path, secrets_path, args.force)
    # Only paths and variable names are printed; never values.
    result["note"] = "env/secrets files are 0600; plaintext API keys and admin token stay in the secrets file"
    out(json.dumps(result, ensure_ascii=False, sort_keys=True))
    return 0


def cmd_render_config(args: argparse.Namespace) -> int:
    secrets = load_secrets(Path(args.secrets_file).resolve())
    config = render_base_config(secrets)
    target = Path(args.out).resolve()
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(config_text(config), encoding="utf-8")
    target.chmod(0o600)
    summary = {
        "output": str(target),
        "routes": len(config["routes"]),
        "api_keys": len(config["api-keys"]),
        "schemaVersion": config["schemaVersion"],
    }
    out(json.dumps(summary, ensure_ascii=False, sort_keys=True))
    return 0


def _wait_nacos_registration(
    client: NacosClient,
    namespace: str,
    timeout: float = 120.0,
) -> Dict[str, Any]:
    expected = {
        "demo-provider": {("v1", "8082", 5.0), ("v2", "8082", 1.0)},
        "demo-dubbo-provider": {("v1", "20880", 5.0), ("v2", "20880", 1.0)},
    }

    def probe() -> Optional[Dict[str, Any]]:
        summary: Dict[str, Any] = {}
        for service, wanted in expected.items():
            instances = client.list_instances(service, "DEFAULT_GROUP", namespace)
            present = set()
            safe_instances = []
            for instance in instances:
                metadata = instance.get("metadata") or {}
                version = str(metadata.get("argusgate.service.version", ""))
                port = str(instance.get("port"))
                weight = float(instance.get("weight", 0.0))
                safe_instances.append(
                    {
                        "ip": instance.get("ip"),
                        "port": instance.get("port"),
                        "weight": weight,
                        "healthy": instance.get("healthy"),
                        "enabled": instance.get("enabled"),
                        "metadata": {
                            key: metadata.get(key)
                            for key in (
                                "scheme",
                                "argusgate.sdk.version",
                                "argusgate.service.version",
                            )
                            if key in metadata
                        },
                    }
                )
                metadata_ok = (
                    metadata.get("argusgate.sdk.version") == "1"
                    and metadata.get("scheme") in ("http", "dubbo")
                    and metadata.get("argusgate.service.version") in ("v1", "v2")
                )
                if (
                    instance.get("healthy") is True
                    and instance.get("enabled") is True
                    and metadata_ok
                    and (version, port, round(weight, 2)) in wanted
                ):
                    present.add((version, port, round(weight, 2)))
            summary[service] = {"instances": safe_instances, "complete": present == wanted}
            if present != wanted:
                return None
        return summary

    return wait_until("Nacos SDK registrations for both demo services", probe, timeout=timeout, interval=1.0)


def _verify_nacos_readback(
    nacos: NacosClient,
    center: CenterClient,
    version_id: str,
    namespace: str,
    timeout: float = 20.0,
) -> Dict[str, Any]:
    content_response = center.version_content(version_id)
    if content_response["status"] != 200:
        raise DrillError(f"center content read failed status={content_response['status']}")
    expected = content_response["text"]

    def probe() -> Optional[Dict[str, Any]]:
        actual = nacos.read_config("argusgate-gateway.json", "ARGUSGATE", namespace)
        if actual is not None and actual == expected:
            return {
                "match": True,
                "bytes": len(actual.encode("utf-8")),
                "sha256": sha256_hex(actual),
                "md5": md5_hex(actual),
            }
        return None

    return wait_until("Nacos config readback matching center version", probe, timeout=timeout, interval=0.5)


def cmd_prepare(args: argparse.Namespace) -> int:
    env_path = Path(args.env_file).resolve()
    secrets_path = Path(args.secrets_file).resolve()
    runtime_dir = Path(args.runtime_dir).resolve()
    project = args.project
    log_path = prepare_runtime(runtime_dir)
    result: Dict[str, Any] = {
        "project": project,
        "startedAt": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "steps": {},
    }
    try:
        env = read_env_file(env_path)
        secrets = load_secrets(secrets_path)
        check_private_file(env_path, "env file")
        check_private_file(secrets_path, "secrets file")
        required = [
            "NACOS_USERNAME",
            "NACOS_PASSWORD",
            "NACOS_NAMESPACE",
            "REDIS_PASSWORD",
            "ARGUSGATE_CENTER_DB_NAME",
            "ARGUSGATE_CENTER_DB_USERNAME",
            "ARGUSGATE_CENTER_DB_PASSWORD",
            "ARGUSGATE_CENTER_ADMIN_TOKEN_HASH",
            "DRILL_PROVIDER_A_API_KEY",
            "DRILL_PROVIDER_B_API_KEY",
        ]
        missing = [key for key in required if not env.get(key)]
        if missing:
            raise DrillError("missing required env variables: " + ",".join(missing))

        out("[prepare] static compose validation")
        compose(project, env_path, ["config", "--quiet"], timeout=60, log_path=log_path)
        result["steps"]["composeConfig"] = "ok"

        if not args.skip_build:
            out("[prepare] building images (this can take several minutes on a 4 vCPU host)")
            build_services = ["gateway-core", "gateway-center", "demo-provider-a", "fake-llm-primary"]
            for service in build_services:
                out(f"[prepare] building image for {service}")
                compose(
                    project,
                    env_path,
                    ["build", service],
                    timeout=args.build_timeout,
                    log_path=log_path,
                )
            result["steps"]["build"] = {"services": build_services, "status": "ok"}
        else:
            out("[prepare] skipping image build")
            result["steps"]["build"] = {"status": "skipped"}

        out("[prepare] starting infrastructure: nacos redis postgres")
        compose(
            project,
            env_path,
            ["up", "-d", "nacos", "redis", "postgres"],
            timeout=300,
            log_path=log_path,
        )
        for service, timeout in (("nacos", 240), ("redis", 60), ("postgres", 120)):
            health = wait_service(project, service, timeout=timeout)
            result["steps"].setdefault("infrastructure", {})[service] = health
            out(f"[prepare] {service}: {health}")

        nacos = NacosClient(
            os.environ.get("NACOS_CONSOLE_URL", "http://127.0.0.1:18080"),
            env["NACOS_USERNAME"],
            env["NACOS_PASSWORD"],
        )
        out("[prepare] initializing/checking Nacos admin login")
        nacos.login()
        result["steps"]["nacosLogin"] = "ok"

        out("[prepare] starting gateway-center")
        compose(
            project,
            env_path,
            ["up", "-d", "gateway-center"],
            timeout=180,
            log_path=log_path,
        )
        center_health = wait_service(project, "gateway-center", timeout=180)
        wait_until(
            "center readiness",
            lambda: http_json("GET", CENTER_URL + "/actuator/health/readiness", timeout=5.0)["status"] == 200,
            timeout=90,
            interval=1.0,
        )
        result["steps"]["gatewayCenter"] = center_health

        center = CenterClient(secrets["admin_token"])
        view = center.publication()
        namespace = env.get("NACOS_NAMESPACE", "public")
        initial_config = render_base_config(secrets)
        if view.get("desiredVersion") is None:
            out("[prepare] publishing initial drill configuration through gateway-center")
            config_path = runtime_dir / "initial-config.json"
            config_path.write_text(config_text(initial_config), encoding="utf-8")
            config_path.chmod(0o600)
            publish_result = center_publish_config(
                center,
                initial_config,
                "014A initial drill configuration",
                "drill-prepare-initial",
                timeout=90,
            )
            verify = _verify_nacos_readback(nacos, center, publish_result["versionId"], namespace)
            result["steps"]["initialPublish"] = {"center": publish_result, "nacos": verify}
            out(
                "[prepare] initial config published "
                f"version={publish_result['versionId']} revision={publish_result['stateRevision']}"
            )
        else:
            desired = view.get("desiredVersion") or {}
            version_id = desired.get("versionId")
            if not version_id:
                raise DrillError("center publication exists without desired version id")
            verify = _verify_nacos_readback(nacos, center, version_id, namespace)
            result["steps"]["initialPublish"] = {
                "reused": True,
                "center": {"versionId": version_id, "stateRevision": view.get("stateRevision")},
                "nacos": verify,
            }
            out(f"[prepare] reusing existing center version={version_id}")

        out("[prepare] starting demos, fake providers, gateway-core and prometheus")
        compose(
            project,
            env_path,
            [
                "up",
                "-d",
                "fake-llm-primary",
                "fake-llm-fallback",
                "demo-provider-a",
                "demo-provider-b",
                "gateway-core",
                "prometheus",
            ],
            timeout=300,
            log_path=log_path,
        )
        for service, timeout in (
            ("demo-provider-a", 180),
            ("demo-provider-b", 180),
            ("gateway-core", 180),
            ("prometheus", 90),
        ):
            health = wait_service(project, service, timeout=timeout)
            result["steps"].setdefault("application", {})[service] = health
            out(f"[prepare] {service}: {health}")

        for name, base_url in (
            ("fake-llm-primary", "http://127.0.0.1:18091"),
            ("fake-llm-fallback", "http://127.0.0.1:18092"),
        ):
            wait_until(
                f"{name} stats endpoint",
                lambda base=base_url: (request("GET", base + "/_drill/stats", timeout=3.0)["status"] == 200),
                timeout=30,
                interval=0.5,
            )

        wait_gateway_ready(timeout=180)
        out("[prepare] gateway readiness UP")
        components = wait_dependencies_ready(timeout=60)
        result["steps"]["gatewayDependencies"] = components
        wait_until(
            "gateway port binding observation",
            lambda: bool(published_ports(project)),
            timeout=30,
            interval=1.0,
        )
        ports = published_ports(project)
        bad_bindings = []
        for entry in ports:
            for binding in entry["ports"].split(","):
                binding = binding.strip()
                if "->" in binding and not binding.startswith("127.0.0.1:"):
                    bad_bindings.append({"name": entry["name"], "binding": binding})
        if bad_bindings:
            raise DrillError("non-loopback published port detected: " + json.dumps(bad_bindings))
        result["steps"]["publishedPorts"] = ports

        out("[prepare] waiting for SDK registrations in Nacos")
        registrations = _wait_nacos_registration(nacos, namespace, timeout=120)
        result["steps"]["nacosRegistrations"] = registrations

        out("[prepare] waiting for Prometheus target")
        wait_until(
            "prometheus scrape of gateway-core",
            lambda: prometheus_scalar('up{job="argusgate"}') == 1.0,
            timeout=90,
            interval=2.0,
        )
        result["steps"]["prometheus"] = "up"

        probe = request(
            "GET",
            "http://127.0.0.1:8080/api/http/echo?probe=prepare",
            {"X-API-Key": secrets["api_key_a"]},
            timeout=10.0,
        )
        if probe["status"] != 200:
            raise DrillError(f"initial gateway HTTP probe failed status={probe['status']}")
        result["steps"]["initialHttpProbe"] = {
            "status": probe["status"],
            "traceId": probe["headers"].get("x-trace-id"),
            "elapsedMs": probe["elapsed_ms"],
        }
        snapshot = http_json("GET", "http://127.0.0.1:18081/actuator/configsnapshot", timeout=5.0)
        result["steps"]["snapshot"] = {
            "status": snapshot["status"],
            "configVersion": (snapshot["json"] or {}).get("configVersion"),
            "routeCount": (snapshot["json"] or {}).get("routeCount"),
            "source": (snapshot["json"] or {}).get("source"),
        }
        result["status"] = "ok"
        result["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
        write_json(evidence_dir(runtime_dir) / "prepare.json", result)
        out("[prepare] OK")
        return 0
    except Exception as exc:
        result["status"] = "failed"
        result["error"] = redact(str(exc))
        result["finishedAt"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
        write_json(evidence_dir(runtime_dir) / "prepare.json", result)
        out(f"[prepare] FAILED: {result['error']}")
        out("[prepare] containers may still be running; run cleanup.sh after collecting logs")
        return 1


def cmd_cleanup(args: argparse.Namespace) -> int:
    env_path = Path(args.env_file).resolve()
    secrets_path = Path(args.secrets_file).resolve()
    project = args.project
    runtime_dir = Path(args.runtime_dir).resolve()
    log_path = prepare_runtime(runtime_dir)
    summary: Dict[str, Any] = {"project": project, "steps": {}}
    try:
        result = compose(
            project,
            env_path,
            ["down", "-v", "--remove-orphans", "--timeout", "30"],
            timeout=240,
            log_path=log_path,
            check=False,
        )
        summary["steps"]["composeDownRc"] = result.returncode
        containers = docker(
            ["ps", "-aq", "--filter", f"label=com.docker.compose.project={project}"],
            check=False,
        )
        networks = docker(
            ["network", "ls", "-q", "--filter", f"label=com.docker.compose.project={project}"],
            check=False,
        )
        volumes = docker(
            ["volume", "ls", "-q", "--filter", f"label=com.docker.compose.project={project}"],
            check=False,
        )
        summary["remaining"] = {
            "containers": len([line for line in containers.splitlines() if line.strip()]),
            "networks": len([line for line in networks.splitlines() if line.strip()]),
            "volumes": len([line for line in volumes.splitlines() if line.strip()]),
        }
        if args.delete_credentials and secrets_path.exists():
            secrets_path.unlink()
            summary["steps"]["credentialsDeleted"] = True
        if result.returncode != 0 or any(summary["remaining"].values()):
            summary["status"] = "failed"
            out(json.dumps(summary, ensure_ascii=False, sort_keys=True))
            return 1
        summary["status"] = "ok"
        write_json(evidence_dir(runtime_dir) / "cleanup.json", summary)
        out(json.dumps(summary, ensure_ascii=False, sort_keys=True))
        return 0
    except Exception as exc:
        summary["status"] = "failed"
        summary["error"] = redact(str(exc))
        out(json.dumps(summary, ensure_ascii=False, sort_keys=True))
        return 1


def cmd_status(args: argparse.Namespace) -> int:
    env_path = Path(args.env_file).resolve()
    project = args.project
    summary: Dict[str, Any] = {"project": project, "services": {}}
    for service in ALL_SERVICES:
        cid = container_id(project, service, include_stopped=True)
        if not cid:
            summary["services"][service] = {"container": None, "state": "absent"}
        else:
            summary["services"][service] = {
                "container": cid[:12],
                "state": container_status(cid),
                "health": container_health(cid),
            }
    response = gateway_health()
    summary["gatewayReadiness"] = {
        "http": response["status"],
        "status": (response["json"] or {}).get("status"),
    }
    snapshot = http_json("GET", "http://127.0.0.1:18081/actuator/configsnapshot", timeout=3.0)
    summary["configVersion"] = (snapshot["json"] or {}).get("configVersion") if snapshot["status"] == 200 else None
    out(json.dumps(summary, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


def cmd_verify(args: argparse.Namespace) -> int:
    from verify_core import run_verify  # imported lazily to keep init/prepare usable independently

    return run_verify(
        args.project,
        Path(args.env_file).resolve(),
        Path(args.secrets_file).resolve(),
        Path(args.runtime_dir).resolve(),
    )


def cmd_bench(args: argparse.Namespace) -> int:
    from bench_core import run_bench

    return run_bench(
        env_file=Path(args.env_file).resolve(),
        secrets_file=Path(args.secrets_file).resolve(),
        runtime_dir=Path(args.runtime_dir).resolve(),
        project=args.project,
        rounds=args.rounds,
        duration=args.duration,
        warmup=args.warmup,
        scenarios=args.scenarios,
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", default=DEFAULT_PROJECT)
    sub = parser.add_subparsers(dest="command", required=True)

    def add_project(command: argparse.ArgumentParser) -> None:
        command.add_argument("--project", default=argparse.SUPPRESS)

    init_cmd = sub.add_parser("init-env", help="generate fresh 0600 local drill credentials")
    init_cmd.add_argument("--env-file", required=True)
    init_cmd.add_argument("--secrets-file", required=True)
    init_cmd.add_argument("--force", action="store_true")
    add_project(init_cmd)
    init_cmd.set_defaults(func=cmd_init_env)

    render_cmd = sub.add_parser("render-config", help="render the drill gateway config with key hashes")
    render_cmd.add_argument("--secrets-file", required=True)
    render_cmd.add_argument("--out", required=True)
    add_project(render_cmd)
    render_cmd.set_defaults(func=cmd_render_config)

    prepare_cmd = sub.add_parser("prepare", help="build and start the isolated drill stack")
    prepare_cmd.add_argument("--env-file", required=True)
    prepare_cmd.add_argument("--secrets-file", required=True)
    prepare_cmd.add_argument("--runtime-dir", required=True)
    prepare_cmd.add_argument("--skip-build", action="store_true")
    prepare_cmd.add_argument("--build-timeout", type=float, default=3600.0)
    add_project(prepare_cmd)
    prepare_cmd.set_defaults(func=cmd_prepare)

    verify_cmd = sub.add_parser("verify", help="run the 014A real-component drill scenarios")
    verify_cmd.add_argument("--env-file", required=True)
    verify_cmd.add_argument("--secrets-file", required=True)
    verify_cmd.add_argument("--runtime-dir", required=True)
    add_project(verify_cmd)
    verify_cmd.set_defaults(func=cmd_verify)

    bench_cmd = sub.add_parser("bench", help="run the 014B benchmark scenarios")
    bench_cmd.add_argument("--env-file", required=True)
    bench_cmd.add_argument("--secrets-file", required=True)
    bench_cmd.add_argument("--runtime-dir", required=True)
    bench_cmd.add_argument("--rounds", type=int, default=3)
    bench_cmd.add_argument("--duration", type=float, default=10.0)
    bench_cmd.add_argument("--warmup", type=float, default=2.0)
    bench_cmd.add_argument("--scenarios", default="")
    add_project(bench_cmd)
    bench_cmd.set_defaults(func=cmd_bench)

    cleanup_cmd = sub.add_parser("cleanup", help="remove only this Compose project's containers, network and volumes")
    cleanup_cmd.add_argument("--env-file", required=True)
    cleanup_cmd.add_argument("--secrets-file", required=True)
    cleanup_cmd.add_argument("--runtime-dir", required=True)
    cleanup_cmd.add_argument("--delete-credentials", action="store_true")
    add_project(cleanup_cmd)
    cleanup_cmd.set_defaults(func=cmd_cleanup)

    status_cmd = sub.add_parser("status", help="print project container and gateway readiness summary")
    status_cmd.add_argument("--env-file", required=True)
    add_project(status_cmd)
    status_cmd.set_defaults(func=cmd_status)
    return parser


def main(argv: List[str]) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except DrillError as error:
        out(f"ERROR: {redact(str(error))}")
        return 1
    except KeyboardInterrupt:
        out("interrupted")
        return 130


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
