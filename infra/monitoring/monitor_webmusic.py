#!/usr/bin/env python3
"""
WebMusic uptime monitor for vps1 crontab (/root/alert/monitor_webmusic.py).
Probes the dedicated minimal unauthenticated GET /api/health endpoint instead of
performing password login against a demo account.
"""

import datetime
import json
import os
import sys
import time
import urllib.error
import urllib.request

HEALTH_URL = os.environ.get("WEBMUSIC_HEALTH_URL", "https://music.maifeipin.com/api/health")
PUSH_API_URL = os.environ.get("WEBMUSIC_ALERT_API_URL", "http://127.0.0.1:6969/send_message")
PUSH_API_HEADER_NAME = os.environ.get("WEBMUSIC_ALERT_HEADER_NAME", "X-API-Key")
PUSH_API_TOKEN = os.environ.get("WEBMUSIC_ALERT_API_TOKEN", "")
TIMEOUT_SECONDS = int(os.environ.get("WEBMUSIC_HEALTH_TIMEOUT", "15"))
MAX_RETRIES = int(os.environ.get("WEBMUSIC_HEALTH_RETRIES", "2"))
RETRY_DELAY = int(os.environ.get("WEBMUSIC_HEALTH_RETRY_DELAY", "3"))


def log(msg: str) -> None:
    timestamp = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{timestamp}] {msg}", flush=True)


def send_alert(message: str) -> None:
    timestamp = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    final_msg = f"[{timestamp}] WebMusic 监控告警:\n{message}"
    payload = json.dumps({"message": final_msg}).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if PUSH_API_TOKEN:
        headers[PUSH_API_HEADER_NAME] = PUSH_API_TOKEN

    req = urllib.request.Request(
        PUSH_API_URL,
        data=payload,
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            body = resp.read().decode("utf-8", errors="replace").strip()
            log(f"Alert sent. Status: {resp.status}, Response: {body}")
    except Exception as exc:
        log(f"Failed to send alert: {exc}")


def check_health() -> bool:
    last_error = None
    for attempt in range(1, MAX_RETRIES + 1):
        t0 = time.time()
        req = urllib.request.Request(
            HEALTH_URL,
            headers={"Accept": "application/json", "Cache-Control": "no-cache"},
            method="GET",
        )
        try:
            with urllib.request.urlopen(req, timeout=TIMEOUT_SECONDS) as resp:
                elapsed = time.time() - t0
                body = resp.read().decode("utf-8", errors="replace")
                if resp.status == 200:
                    data = json.loads(body)
                    if data.get("status") == "ok":
                        log(f"Health Check: PASS (attempt={attempt}, elapsed={elapsed:.2f}s)")
                        return True
                    last_error = f"健康检查返回异常负载 (elapsed={elapsed:.2f}s): {body[:160]}"
                else:
                    last_error = f"健康检查返回异常状态码: HTTP {resp.status} (elapsed={elapsed:.2f}s)"
        except urllib.error.HTTPError as exc:
            elapsed = time.time() - t0
            last_error = f"健康检查失败: HTTP {exc.code} (elapsed={elapsed:.2f}s)"
        except Exception as exc:
            elapsed = time.time() - t0
            last_error = f"健康检查异常 (elapsed={elapsed:.2f}s): {exc}"

        log(f"FAIL attempt {attempt}/{MAX_RETRIES}: {last_error}")
        if attempt < MAX_RETRIES:
            time.sleep(RETRY_DELAY)

    send_alert(f"连续 {MAX_RETRIES} 次健康检查失败 ({HEALTH_URL}):\n{last_error}")
    return False


if __name__ == "__main__":
    if not check_health():
        sys.exit(1)
