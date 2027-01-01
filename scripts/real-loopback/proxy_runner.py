"""Run the real ViaProxy 3.5.1 loopback proxy and feed its console commands.

This file is only a disposable launcher for manual/E2E verification. It performs
no packet translation, snapshotting or assertions; those are done by the built
PlayerKernel plugin. Every newly created *.txt in --command-dir is written once
to ViaProxy's stdin. Keep the proxy console private to the test run.

Requires Python 3.9+ and a built plugin JAR installed in proxy/plugins/.
"""
from __future__ import annotations

import argparse
import subprocess
import time
from pathlib import Path


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--java", required=True)
    p.add_argument("--proxy-dir", required=True, type=Path)
    p.add_argument("--source-playerdata", required=True, type=Path)
    p.add_argument("--target-playerdata-dir", required=True, type=Path)
    p.add_argument("--bind", default="127.0.0.1:25801")
    p.add_argument("--target", default="127.0.0.1:25701")
    p.add_argument("--log", required=True, type=Path)
    p.add_argument("--pid-file", required=True, type=Path)
    p.add_argument("--command-dir", required=True, type=Path)
    p.add_argument("--viaproxy-jar", default="ViaProxy.jar")
    a = p.parse_args()

    a.command_dir.mkdir(parents=True, exist_ok=True)
    command = [
        a.java, "-Xms128m", "-Xmx384m", "-XX:MaxMetaspaceSize=160m",
        "-XX:+UseSerialGC", "-XX:ReservedCodeCacheSize=48m",
        "-Dfile.encoding=UTF-8",
        "-Dplayerkernel.handoff.playerStateMode=offline-file-snapshot",
        f"-Dplayerkernel.handoff.sourcePlayerData={a.source_playerdata}",
        f"-Dplayerkernel.handoff.targetPlayerDataDir={a.target_playerdata_dir}",
        "-Dplayerkernel.handoff.includePlayerProgress=true",
        "-jar", str(a.proxy_dir / a.viaproxy_jar), "cli",
        "--bind-address", a.bind, "--target-address", a.target,
        "--auth-method", "NONE", "--proxy-online-mode", "false",
    ]
    with a.log.open("wb", buffering=0) as log:
        proc = subprocess.Popen(command, cwd=str(a.proxy_dir), stdin=subprocess.PIPE,
                                stdout=log, stderr=subprocess.STDOUT)
        a.pid_file.write_text(str(proc.pid), encoding="ascii")
        sent: set[str] = set()
        try:
            while proc.poll() is None:
                for path in sorted(a.command_dir.glob("*.txt")):
                    if path.name in sent:
                        continue
                    try:
                        text = path.read_text(encoding="utf-8-sig").strip()
                    except OSError:
                        continue
                    sent.add(path.name)
                    if text:
                        assert proc.stdin is not None
                        proc.stdin.write((text + "\n").encode("utf-8"))
                        proc.stdin.flush()
                time.sleep(0.1)
        finally:
            if proc.poll() is None:
                proc.terminate()
            try:
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=10)


if __name__ == "__main__":
    main()
