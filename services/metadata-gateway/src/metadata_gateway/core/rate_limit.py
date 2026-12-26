from __future__ import annotations

import asyncio
import math
import time
from collections import deque


class SlidingWindowRateLimiter:
    """Per-client sliding window rate limiter (requests per 60 seconds)."""

    def __init__(self, max_requests_per_minute: int) -> None:
        self.max_requests = max(1, max_requests_per_minute)
        self.window_seconds = 60.0
        self._buckets: dict[str, deque[float]] = {}
        self._lock = asyncio.Lock()

    async def allow(self, key: str) -> tuple[bool, int]:
        """Check and record one request for `key`. Returns `(allowed, retry_after_seconds)`."""
        now = time.monotonic()
        cutoff = now - self.window_seconds
        async with self._lock:
            bucket = self._buckets.get(key)
            if bucket is None:
                bucket = deque()
                self._buckets[key] = bucket
            while bucket and bucket[0] <= cutoff:
                bucket.popleft()
            if len(bucket) >= self.max_requests:
                retry_after = max(1, math.ceil(self.window_seconds - (now - bucket[0])))
                return False, retry_after
            bucket.append(now)
            # Prune idle keys occasionally
            if len(self._buckets) > 1024:
                stale_keys = [k for k, q in self._buckets.items() if not q or q[-1] <= cutoff]
                for k in stale_keys:
                    del self._buckets[k]
            return True, 0


class SerialIntervalLimiter:
    """Serializes calls and enforces a minimum spacing between consecutive requests."""

    def __init__(self, min_interval_seconds: float) -> None:
        self.min_interval_seconds = max(0.0, min_interval_seconds)
        self._lock = asyncio.Lock()
        self._last_started: float = 0.0

    async def acquire(self) -> None:
        async with self._lock:
            if self.min_interval_seconds > 0 and self._last_started > 0:
                elapsed = time.monotonic() - self._last_started
                remaining = self.min_interval_seconds - elapsed
                if remaining > 0:
                    await asyncio.sleep(remaining)
            self._last_started = time.monotonic()


class CircuitBreaker:
    """Simple consecutive-failure circuit breaker with cooldown auto-recovery."""

    def __init__(self, failure_threshold: int = 3, cooldown_seconds: int = 900) -> None:
        self.failure_threshold = max(1, failure_threshold)
        self.cooldown_seconds = max(1, cooldown_seconds)
        self.consecutive_failures: int = 0
        self.last_error: str | None = None
        self._opened_at: float | None = None

    @property
    def is_open(self) -> bool:
        if self._opened_at is None:
            return False
        if (time.monotonic() - self._opened_at) >= self.cooldown_seconds:
            # Cooldown expired -> allow half-open probe
            return False
        return True

    @property
    def remaining_cooldown_seconds(self) -> int:
        if self._opened_at is None:
            return 0
        rem = self.cooldown_seconds - (time.monotonic() - self._opened_at)
        return max(0, math.ceil(rem))

    def record_success(self) -> None:
        self.consecutive_failures = 0
        self.last_error = None
        self._opened_at = None

    def record_failure(self, reason: str) -> None:
        self.consecutive_failures += 1
        self.last_error = reason
        if self.consecutive_failures >= self.failure_threshold:
            self._opened_at = time.monotonic()

    def force_open(self, reason: str) -> None:
        self.consecutive_failures = max(self.consecutive_failures, self.failure_threshold)
        self.last_error = reason
        self._opened_at = time.monotonic()

    def reset(self) -> None:
        self.record_success()
