#!/usr/bin/env python3
"""Idempotently bootstrap Nacos 3 auth, initial gateway config, and center baseline for E2E."""
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
RUNTIME_DIR = SCRIPT_DIR / ".runtime"


def load_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip()
    return values


def request(url: str, method: str = "GET", data: bytes | None = None,
            headers: dict[str, str] | None = None, timeout: int = 10) -> tuple[int, str]:
    req = urllib.request.Request(url, data=data, headers=headers or {}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", errors="replace")


def wait_for(name: str, check_fn, timeout_s: int = 120) -> None:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            if check_fn():
                print(f"[seed] {name} ready")
                return
        except Exception:
            pass
        time.sleep(2)
    raise RuntimeError(f"Timed out waiting for {name}")


def init_nacos_admin(console_url: str, password: str) -> None:
    status, body = request(f"{console_url}/v3/console/server/state")
    if status == 200 and '"auth_admin_request":"false"' in body.replace(" ", "").lower():
        print("[seed] Nacos admin already initialized")
        return
    if status == 200 and '"auth_admin_request":false' in body.replace(" ", "").lower():
        print("[seed] Nacos admin already initialized")
        return
    form = urllib.parse.urlencode({"password": password}).encode("utf-8")
    status, body = request(
        f"{console_url}/v3/auth/user/admin",
        method="POST",
        data=form,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )
    if status in (200, 409):
        print(f"[seed] Nacos admin init status={status}")
        return
    raise RuntimeError(f"Failed to init Nacos admin: status={status}")


def nacos_login(api_url: str, username: str, password: str) -> str:
    form = urllib.parse.urlencode({"username": username, "password": password}).encode("utf-8")
    status, body = request(
        f"{api_url}/nacos/v3/auth/user/login",
        method="POST",
        data=form,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )
    if status != 200:
        raise RuntimeError(f"Nacos login failed: status={status}")
    payload = json.loads(body)
    token = payload.get("accessToken") or payload.get("data", {}).get("accessToken")
    if not token:
        raise RuntimeError("Nacos login response missing accessToken")
    return token


def publish_nacos_config(api_url: str, token: str, namespace: str, content: str) -> None:
    form = urllib.parse.urlencode({
        "namespaceId": namespace,
        "groupName": "ARGUSGATE",
        "dataId": "argusgate-gateway.json",
        "content": content,
        "type": "json",
    }).encode("utf-8")
    status, body = request(
        f"{api_url}/nacos/v3/admin/cs/config",
        method="POST",
        data=form,
        headers={
            "Content-Type": "application/x-www-form-urlencoded",
            "accessToken": token,
        },
    )
    if status == 200:
        print("[seed] Published argusgate-gateway.json to Nacos")
        return
    # Fallback to v1 OpenAPI in case v3 path differs.
    v1_form = urllib.parse.urlencode({
        "tenant": "" if namespace == "public" else namespace,
        "group": "ARGUSGATE",
        "dataId": "argusgate-gateway.json",
        "content": content,
        "type": "json",
        "accessToken": token,
    }).encode("utf-8")
    v1_status, _ = request(
        f"{api_url}/nacos/v1/cs/configs",
        method="POST",
        data=v1_form,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
    )
    if v1_status != 200:
        raise RuntimeError(f"Failed to publish Nacos config: v3={status}, v1={v1_status}")
    print("[seed] Published argusgate-gateway.json to Nacos (v1 API)")


def import_center_baseline(center_url: str, admin_token: str) -> None:
    headers = {
        "Authorization": f"Bearer {admin_token}",
        "Content-Type": "application/json",
    }
    status, body = request(f"{center_url}/api/v1/publication", headers=headers)
    if status == 200:
        pub = json.loads(body)
        if pub.get("confirmedVersion"):
            print(f"[seed] Center baseline already imported: v{pub['confirmedVersion']['versionNumber']}")
            return
    payload = json.dumps({"changeReason": "e2e initial baseline"}).encode("utf-8")
    status, body = request(
        f"{center_url}/api/v1/publication/import-current",
        method="POST",
        data=payload,
        headers=headers,
    )
    if status in (200, 201):
        print("[seed] Imported current Nacos config into gateway-center")
        return
    if status == 409:
        print("[seed] Center baseline already present (409)")
        return
    raise RuntimeError(f"Failed to import center baseline: status={status} body={body[:200]}")


def main() -> int:
    mode = sys.argv[1] if len(sys.argv) > 1 else "all"
    compose_env = load_env(RUNTIME_DIR / "compose.env")
    secrets_env = load_env(RUNTIME_DIR / "secrets.env")

    nacos_api = os.environ.get("E2E_NACOS_API_URL", "http://127.0.0.1:8848")
    nacos_console = os.environ.get("E2E_NACOS_CONSOLE_URL", "http://127.0.0.1:18080")
    center_url = os.environ.get("E2E_CENTER_URL", "http://127.0.0.1:8081")

    if mode in ("all", "nacos"):
        wait_for("Nacos console", lambda: request(f"{nacos_console}/v3/console/server/state")[0] == 200)
        init_nacos_admin(nacos_console, compose_env["NACOS_PASSWORD"])
        token = nacos_login(nacos_api, compose_env["NACOS_USERNAME"], compose_env["NACOS_PASSWORD"])

        config = json.loads((SCRIPT_DIR / "config-template.json").read_text(encoding="utf-8"))
        config["api-keys"][0]["key-hash"] = secrets_env["E2E_API_KEY_HASH"]
        content = json.dumps(config, ensure_ascii=False, indent=2) + "\n"
        publish_nacos_config(nacos_api, token, compose_env.get("NACOS_NAMESPACE", "public"), content)

    if mode in ("all", "center"):
        wait_for("gateway-center readiness", lambda: request(f"{center_url}/actuator/health/readiness")[0] == 200)
        import_center_baseline(center_url, secrets_env["E2E_ADMIN_TOKEN"])

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
