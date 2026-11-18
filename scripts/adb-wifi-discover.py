#!/usr/bin/env python3
"""
ADB Wi-Fi auto-discovery tool for BestiaPop.
Detects Android Wireless Debugging endpoint (IP:PORT) on the local network
without requiring USB debugging or manual port entry.
"""

import asyncio
import os
import re
import socket
import subprocess
import sys


def is_endpoint_open(ip: str, port: int, timeout: float = 0.25) -> bool:
    """Quickly verify if a TCP port is open and responding."""
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except Exception:
        return False


def load_env_credentials() -> dict[str, str]:
    """Load configuration from .env if present in project root."""
    env_path = os.path.join(os.path.dirname(__file__), "..", ".env")
    if not os.path.isfile(env_path):
        return {}
    data: dict[str, str] = {}
    try:
        with open(env_path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#"):
                    continue
                m = re.match(r"^(?:export\s+)?([A-Za-z0-9_ -]+)\s*[:=]\s*(.*)$", line)
                if m:
                    key = m.group(1).strip().upper().replace(" ", "_").replace("-", "_")
                    val = m.group(2).strip()
                    data[key] = val
    except Exception:
        pass
    return data


def get_mdns_services() -> list[str]:
    """Try getting adb services announced via mDNS, returning only responsive ones."""
    try:
        out = subprocess.check_output(
            ["adb", "mdns", "services"],
            stderr=subprocess.DEVNULL,
            timeout=2.0,
            text=True,
        )
        endpoints = []
        for line in out.strip().splitlines():
            # Format: <instance>  _adb-tls-connect._tcp  <IP>:<PORT>
            # or: <instance>  _adb._tcp  <IP>:<PORT>
            parts = line.split()
            if len(parts) >= 3 and ("_adb" in parts[1] or "_tcp" in parts[1]):
                ep = parts[-1]
                if ":" in ep and re.match(r"^\d+\.\d+\.\d+\.\d+:\d+$", ep):
                    endpoints.append(ep)

        # Filter out stale/unreachable mDNS entries
        valid = []
        for ep in endpoints:
            host, port_str = ep.split(":")
            if is_endpoint_open(host, int(port_str)):
                valid.append(ep)
        return valid
    except Exception:
        return []


def get_candidate_ips():
    """Get candidate IPv4 addresses from arp/neighbor cache on local subnet."""
    ips = set()
    try:
        with open("/proc/net/arp", "r", encoding="utf-8") as f:
            for line in f:
                parts = line.split()
                if len(parts) >= 4 and parts[0] != "IP":
                    ip, flags, hw = parts[0], parts[2], parts[3]
                    # Exclude incomplete / zeroed MACs and localhost
                    if flags != "0x0" and hw != "00:00:00:00:00:00" and not ip.startswith("127."):
                        ips.add(ip)
    except Exception:
        pass

    try:
        out = subprocess.check_output(
            ["ip", "-4", "neigh"],
            stderr=subprocess.DEVNULL,
            timeout=1.0,
            text=True,
        )
        for line in out.splitlines():
            parts = line.split()
            if parts and re.match(r"^\d+\.\d+\.\d+\.\d+$", parts[0]):
                ips.add(parts[0])
    except Exception:
        pass

    # Filter out gateway IP if known
    try:
        out = subprocess.check_output(
            ["ip", "route"],
            stderr=subprocess.DEVNULL,
            timeout=1.0,
            text=True,
        )
        for line in out.splitlines():
            if line.startswith("default via"):
                gw = line.split()[2]
                ips.discard(gw)
    except Exception:
        pass

    # Filter out docker/virtual bridges if possible (e.g. 172.17.*, 172.20.*)
    filtered = [ip for ip in ips if not ip.startswith("172.")]
    return sorted(filtered)


async def check_port(ip: str, port: int, sem: asyncio.Semaphore) -> int | None:
    async with sem:
        try:
            _, writer = await asyncio.wait_for(
                asyncio.open_connection(ip, port),
                timeout=0.15,
            )
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass
            return port
        except Exception:
            return None


async def find_adb_port(ip: str, start_port: int = 30000, end_port: int = 50000) -> int | None:
    # 1. Check default port 5555 first
    try:
        _, writer = await asyncio.wait_for(
            asyncio.open_connection(ip, 5555),
            timeout=0.2,
        )
        writer.close()
        await writer.wait_closed()
        return 5555
    except Exception:
        pass

    # 2. Check Android 11+ dynamic port range
    sem = asyncio.Semaphore(1000)
    tasks = [asyncio.create_task(check_port(ip, p, sem)) for p in range(start_port, end_port + 1)]
    found = None
    for f in asyncio.as_completed(tasks):
        res = await f
        if res is not None:
            found = res
            for t in tasks:
                t.cancel()
            break
    return found


async def main():
    env = load_env_credentials()
    target_ip = sys.argv[1] if len(sys.argv) > 1 else env.get("ANDROID_IP")

    # Step 0: Check if endpoint from .env is directly open
    if target_ip and env.get("ANDROID_PORT"):
        try:
            env_port = int(env["ANDROID_PORT"])
            if is_endpoint_open(target_ip, env_port):
                print(f"{target_ip}:{env_port}")
                return 0
        except ValueError:
            pass

    # Step 1: Responsive mDNS check
    mdns_endpoints = get_mdns_services()
    if target_ip:
        for ep in mdns_endpoints:
            if ep.startswith(target_ip + ":"):
                print(ep)
                return 0
    elif mdns_endpoints:
        print(mdns_endpoints[0])
        return 0

    # Step 2: Target IP port scan
    if target_ip:
        port = await find_adb_port(target_ip)
        if port:
            print(f"{target_ip}:{port}")
            return 0
        return 1

    # Step 3: Scan candidate local IPs if no IP specified
    candidate_ips = get_candidate_ips()
    for ip in candidate_ips:
        port = await find_adb_port(ip)
        if port:
            print(f"{ip}:{port}")
            return 0

    return 1


if __name__ == "__main__":
    code = asyncio.run(main())
    sys.exit(code or 0)
