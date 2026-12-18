#!/usr/bin/env python3
"""Install/update the latest stable official ViaProxy GitHub Release."""

import datetime
import hashlib
import json
import os
import re
import shutil
import sys
from concurrent.futures import ThreadPoolExecutor, as_completed
import tempfile
import urllib.request
import zipfile
from pathlib import Path

REPOSITORY = "ViaVersion/ViaProxy"
API_HEADERS = {
    "User-Agent": "NekoProxy-AutoUpdater",
    "Accept": "application/vnd.github+json",
}


def get_json(url):
    request = urllib.request.Request(url, headers=API_HEADERS)
    with urllib.request.urlopen(request, timeout=30) as response:
        return json.load(response)


def download(url, destination, expected_size):
    """Download with four HTTP Range workers; fall back if Range is unsupported."""
    probe = urllib.request.Request(
        url, headers={"User-Agent": API_HEADERS["User-Agent"], "Range": "bytes=0-0"}
    )
    with urllib.request.urlopen(probe, timeout=30) as response:
        content_range = response.headers.get("Content-Range", "")
        if response.status != 206 or not content_range.startswith("bytes 0-0/"):
            with open(destination, "wb") as output:
                shutil.copyfileobj(response, output)
            return
        total = int(content_range.rsplit("/", 1)[1])

    if total <= 0 or (expected_size and total != int(expected_size)):
        raise RuntimeError(f"Range 探测得到的文件大小异常：{total}")

    workers = 32
    chunk_size = (total + workers - 1) // workers
    parts = [Path(str(destination) + f".part{i}") for i in range(workers)]

    def fetch_part(index):
        start = index * chunk_size
        end = min(total - 1, start + chunk_size - 1)
        if start >= total:
            return
        request = urllib.request.Request(
            url,
            headers={
                "User-Agent": API_HEADERS["User-Agent"],
                "Range": f"bytes={start}-{end}",
            },
        )
        with urllib.request.urlopen(request, timeout=120) as response:
            if response.status != 206:
                raise RuntimeError(f"分片 {index} 未收到 HTTP 206")
            expected = end - start + 1
            data = response.read()
            if len(data) != expected:
                raise RuntimeError(
                    f"分片 {index} 长度不匹配：期望 {expected}，实际 {len(data)}"
                )
            parts[index].write_bytes(data)

    try:
        print(f"[ViaProxy] 启用 {workers} 路并行下载...")
        with ThreadPoolExecutor(max_workers=workers) as executor:
            futures = [executor.submit(fetch_part, i) for i in range(workers)]
            for future in as_completed(futures):
                future.result()
        with open(destination, "wb") as output:
            for index, part in enumerate(parts):
                if index * chunk_size >= total:
                    continue
                with open(part, "rb") as source:
                    shutil.copyfileobj(source, output)
    except Exception:
        for part in parts:
            part.unlink(missing_ok=True)
        raise
    finally:
        for part in parts:
            part.unlink(missing_ok=True)


def read_state(state_path):
    try:
        return json.loads(state_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def main():
    if len(sys.argv) != 2:
        print("Usage: update-viaproxy.py <target-jar>", file=sys.stderr)
        return 2

    target = Path(sys.argv[1]).resolve()
    state_path = Path(str(target) + ".update-state.json")
    now = datetime.datetime.now(datetime.timezone.utc)

    if target.is_file():
        state = read_state(state_path)
        # Older updater versions stored a CI commit SHA instead of a release
        # tag. Force those installations through the 3.5.1 release migration.
        release_match = re.match(r"^v?(\d+)\.(\d+)\.(\d+)", state.get("release_tag", ""))
        if release_match and tuple(map(int, release_match.groups())) >= (3, 5, 1):
            try:
                checked = datetime.datetime.fromisoformat(
                    state["last_checked_utc"].replace("Z", "+00:00")
                )
                if (now - checked).total_seconds() < 24 * 60 * 60:
                    print("[ViaProxy] 最近 24 小时已检查过官方更新。")
                    return 0
            except (KeyError, TypeError, ValueError):
                pass

    print("[ViaProxy] 正在查询 ViaProxy 官方最新稳定 Release...")
    release = get_json(
        f"https://api.github.com/repos/{REPOSITORY}/releases/latest"
    )
    tag = release.get("tag_name")
    if not tag or release.get("draft") or release.get("prerelease"):
        raise RuntimeError("GitHub 返回的不是正式稳定 Release")

    assets = release.get("assets", [])
    asset = next(
        (
            item for item in assets
            if item.get("name", "").startswith("ViaProxy-")
            and item.get("name", "").endswith(".jar")
            and not item.get("name", "").endswith("+java8.jar")
        ),
        None,
    )
    if not asset or not asset.get("browser_download_url"):
        raise RuntimeError(f"官方 Release {tag} 中没有找到 Java 17+ ViaProxy JAR")

    expected_digest = asset.get("digest", "")
    if not expected_digest.startswith("sha256:"):
        raise RuntimeError("GitHub Release 未提供可验证的 SHA-256 摘要，拒绝安装")

    state = read_state(state_path)
    if (
        target.is_file()
        and state.get("release_tag") == tag
        and state.get("asset_name") == asset["name"]
    ):
        state["last_checked_utc"] = now.isoformat()
        state_path.write_text(json.dumps(state, indent=2), encoding="utf-8")
        print(f"[ViaProxy] 已是最新官方版本 {tag}。")
        return 0

    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="nekoproxy-viaproxy-") as temp_dir:
        staged = Path(temp_dir) / asset["name"]
        print(f"[ViaProxy] 正在下载 {asset['name']}...")
        download(asset["browser_download_url"], staged, asset.get("size"))

        if asset.get("size") and staged.stat().st_size != int(asset["size"]):
            raise RuntimeError(
                f"下载大小不匹配：期望 {asset['size']}，实际 {staged.stat().st_size}"
            )

        digest = hashlib.sha256()
        with open(staged, "rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(chunk)
        actual_digest = digest.hexdigest().lower()
        if actual_digest != expected_digest.split(":", 1)[1].lower():
            raise RuntimeError("ViaProxy JAR SHA-256 校验失败")

        with zipfile.ZipFile(staged) as jar:
            if "net/raphimc/viaproxy/ViaProxy.class" not in jar.namelist():
                raise RuntimeError("下载文件未通过 ViaProxy 主类校验")

        if target.is_file():
            timestamp = now.strftime("%Y%m%d-%H%M%S")
            backup = Path(str(target) + f".backup.{timestamp}")
            shutil.copy2(target, backup)
            print(f"[ViaProxy] 已备份旧版本: {backup}")

        staged_target = Path(str(target) + ".download")
        shutil.copy2(staged, staged_target)
        os.replace(staged_target, target)

    state_path.write_text(
        json.dumps(
            {
                "release_tag": tag,
                "asset_name": asset["name"],
                "sha256": actual_digest,
                "last_checked_utc": now.isoformat(),
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    print(f"[ViaProxy] 已更新到官方 Release: {tag} ({asset['name']})")
    print("[ViaProxy] 新版本将在本次启动中生效。")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as error:
        print(f"[ViaProxy] 自动更新失败，保留现有版本: {error}", file=sys.stderr)
        sys.exit(1)
