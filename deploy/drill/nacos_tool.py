#!/usr/bin/env python3
"""Small Nacos 3 HTTP helper shared by the 014 drill and benchmark scripts.

Uses only the Python standard library. It keeps the Nacos access token and password in
memory, never logs them, and reports only HTTP status codes and content digests.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Any, Dict, List, Optional, Tuple


DEFAULT_BASE = "http://127.0.0.1:18080"
DEFAULT_DATA_ID = "argusgate-gateway.json"
DEFAULT_GROUP = "ARGUSGATE"
DEFAULT_NAMESPACE = "public"


class NacosError(RuntimeError):
    """Safe error carrying no credentials or response bodies."""


def read_env_file(path: str) -> Dict[str, str]:
    values: Dict[str, str] = {}
    with open(path, "r", encoding="utf-8") as handle:
        for raw in handle:
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


def _find_key(node: Any, wanted: str) -> Any:
    if isinstance(node, dict):
        if wanted in node:
            return node[wanted]
        for value in node.values():
            found = _find_key(value, wanted)
            if found is not None:
                return found
    elif isinstance(node, list):
        for value in node:
            found = _find_key(value, wanted)
            if found is not None:
                return found
    return None


def _safe_json(text: str) -> Any:
    try:
        return json.loads(text)
    except Exception:
        return None


class NacosClient:
    def __init__(self, base_url: str, username: str, password: str, timeout: float = 10.0) -> None:
        self.base_url = base_url.rstrip("/")
        self._username = username
        self._password = password
        self.timeout = timeout
        self._token: Optional[str] = None

    def _request(
        self,
        method: str,
        path: str,
        form: Optional[Dict[str, str]] = None,
        headers: Optional[Dict[str, str]] = None,
        timeout: Optional[float] = None,
    ) -> Tuple[Optional[int], str]:
        body = None
        req = urllib.request.Request(self.base_url + path, method=method)
        if form is not None:
            body = urllib.parse.urlencode(form).encode("utf-8")
            req.data = body
            req.add_header("Content-Type", "application/x-www-form-urlencoded")
        for key, value in (headers or {}).items():
            req.add_header(key, value)
        try:
            with urllib.request.urlopen(req, timeout=timeout or self.timeout) as response:
                return response.status, response.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as error:
            return error.code, error.read().decode("utf-8", "replace")
        except Exception as error:  # network errors: keep only the type name
            return None, type(error).__name__

    def login(self) -> None:
        last_code: Optional[int] = None
        for attempt in range(6):
            code, body = self._request(
                "POST",
                "/v3/auth/user/login",
                {"username": self._username, "password": self._password},
            )
            last_code = code
            if code == 200:
                token = _find_key(_safe_json(body), "accessToken")
                if isinstance(token, str) and token:
                    self._token = token
                    return
            time.sleep(1)
        init_code, _ = self._request(
            "POST", "/v3/auth/user/admin", {"password": self._password}
        )
        for attempt in range(30):
            code, body = self._request(
                "POST",
                "/v3/auth/user/login",
                {"username": self._username, "password": self._password},
            )
            last_code = code
            if code == 200:
                token = _find_key(_safe_json(body), "accessToken")
                if isinstance(token, str) and token:
                    self._token = token
                    return
            time.sleep(1)
        raise NacosError(
            f"Nacos login failed login_http={last_code} admin_init_http={init_code}"
        )

    @property
    def token(self) -> str:
        if self._token is None:
            self.login()
        assert self._token is not None
        return self._token

    def _console(
        self, method: str, path: str, form: Optional[Dict[str, str]] = None
    ) -> Tuple[Optional[int], str]:
        code, body = self._request(method, path, form, {"accessToken": self.token})
        if code in (401, 403):
            separator = "&" if "?" in path else "?"
            retry_path = path + separator + "accessToken=" + urllib.parse.quote(self.token)
            code, body = self._request(method, retry_path, form)
        return code, body

    def read_config(
        self,
        data_id: str = DEFAULT_DATA_ID,
        group: str = DEFAULT_GROUP,
        namespace: str = DEFAULT_NAMESPACE,
    ) -> Optional[str]:
        query = urllib.parse.urlencode(
            {"dataId": data_id, "groupName": group, "namespaceId": namespace}
        )
        code, body = self._console("GET", "/v3/console/cs/config?" + query)
        if code != 200:
            return None
        parsed = _safe_json(body)
        if not isinstance(parsed, dict):
            return None
        data = parsed.get("data")
        if isinstance(data, str):
            return data
        if isinstance(data, dict):
            content = data.get("content")
            if isinstance(content, str):
                return content
        content = _find_key(parsed, "content")
        return content if isinstance(content, str) else None

    def publish_config(
        self,
        content: str,
        data_id: str = DEFAULT_DATA_ID,
        group: str = DEFAULT_GROUP,
        namespace: str = DEFAULT_NAMESPACE,
    ) -> Dict[str, Any]:
        digest = hashlib.md5(content.encode("utf-8")).hexdigest()
        form = {
            "dataId": data_id,
            "groupName": group,
            "namespaceId": namespace,
            "content": content,
            "type": "json",
            "appName": "argusgate-drill",
        }
        code, body = self._console("POST", "/v3/console/cs/config", form)
        parsed = _safe_json(body)
        ok = code == 200
        if ok and isinstance(parsed, dict):
            response_code = parsed.get("code")
            if response_code not in (None, 0, 200):
                ok = False
        back = self.read_config(data_id, group, namespace) if ok else None
        readback_match = (
            back is not None
            and hashlib.md5(back.encode("utf-8")).hexdigest() == digest
        )
        return {
            "published": bool(ok and readback_match),
            "http": code,
            "content_md5": digest,
            "readback_match": readback_match,
        }

    def list_instances(
        self,
        service_name: str,
        group: str = "DEFAULT_GROUP",
        namespace: str = DEFAULT_NAMESPACE,
    ) -> List[Dict[str, Any]]:
        query = urllib.parse.urlencode(
            {
                "namespaceId": namespace,
                "groupName": group,
                "serviceName": service_name,
                "pageNo": "1",
                "pageSize": "100",
            }
        )
        candidates = [
            "/v3/console/ns/instance/list?" + query,
            "/v3/console/ns/service/instance/list?" + query,
            "/v1/ns/instance/list?" + query,
        ]
        last_status: Optional[int] = None
        for path in candidates:
            code, body = self._console("GET", path)
            last_status = code
            if code != 200:
                continue
            parsed = _safe_json(body)
            hosts = _find_key(parsed, "hosts") if parsed is not None else None
            if not isinstance(hosts, list):
                data = parsed.get("data") if isinstance(parsed, dict) else None
                if isinstance(data, list):
                    hosts = data
                elif isinstance(data, dict) and isinstance(data.get("hosts"), list):
                    hosts = data["hosts"]
                elif isinstance(data, dict) and isinstance(data.get("pageItems"), list):
                    hosts = data["pageItems"]
            if isinstance(hosts, list):
                normalized = []
                for item in hosts:
                    if not isinstance(item, dict):
                        continue
                    metadata = item.get("metadata")
                    if not isinstance(metadata, dict):
                        metadata = {}
                    normalized.append(
                        {
                            "ip": item.get("ip"),
                            "port": item.get("port"),
                            "weight": item.get("weight"),
                            "healthy": item.get("healthy"),
                            "enabled": item.get("enabled"),
                            "metadata": metadata,
                        }
                    )
                return normalized
        raise NacosError(
            f"Nacos instance listing failed service={service_name} last_http={last_status}"
        )


def main(argv: List[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default=os.environ.get("NACOS_CONSOLE_URL", DEFAULT_BASE))
    parser.add_argument("--env-file", required=True)
    sub = parser.add_subparsers(dest="command", required=True)
    get_cmd = sub.add_parser("get")
    get_cmd.add_argument("--data-id", default=DEFAULT_DATA_ID)
    get_cmd.add_argument("--group", default=DEFAULT_GROUP)
    get_cmd.add_argument("--namespace", default=DEFAULT_NAMESPACE)
    pub_cmd = sub.add_parser("publish")
    pub_cmd.add_argument("--file", required=True)
    pub_cmd.add_argument("--data-id", default=DEFAULT_DATA_ID)
    pub_cmd.add_argument("--group", default=DEFAULT_GROUP)
    pub_cmd.add_argument("--namespace", default=DEFAULT_NAMESPACE)
    inst_cmd = sub.add_parser("instances")
    inst_cmd.add_argument("--service", required=True)
    inst_cmd.add_argument("--group", default="DEFAULT_GROUP")
    inst_cmd.add_argument("--namespace", default=DEFAULT_NAMESPACE)
    sub.add_parser("login-check")
    args = parser.parse_args(argv)

    env = read_env_file(args.env_file)
    username = env.get("NACOS_USERNAME", "")
    password = env.get("NACOS_PASSWORD", "")
    if not username or not password:
        print("NACOS_USERNAME and NACOS_PASSWORD are required in env file", file=sys.stderr)
        return 2
    client = NacosClient(args.base, username, password)
    try:
        if args.command == "login-check":
            client.login()
            print(json.dumps({"login": "ok"}))
        elif args.command == "get":
            content = client.read_config(args.data_id, args.group, args.namespace)
            if content is None:
                print(json.dumps({"found": False}))
                return 1
            print(
                json.dumps(
                    {
                        "found": True,
                        "bytes": len(content.encode("utf-8")),
                        "md5": hashlib.md5(content.encode("utf-8")).hexdigest(),
                    }
                )
            )
        elif args.command == "publish":
            with open(args.file, "r", encoding="utf-8") as handle:
                content = handle.read()
            result = client.publish_config(content, args.data_id, args.group, args.namespace)
            print(json.dumps(result, sort_keys=True))
            return 0 if result["published"] else 1
        elif args.command == "instances":
            instances = client.list_instances(args.service, args.group, args.namespace)
            print(json.dumps({"service": args.service, "instances": instances}, sort_keys=True))
    except NacosError as error:
        print(str(error), file=sys.stderr)
        return 3
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
