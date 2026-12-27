from __future__ import annotations

import math
from collections import Counter, deque


class GatewayMetrics:
    """Lightweight in-memory telemetry for request volume, cache hit rate, and latency P95."""

    def __init__(self, latency_window: int = 2000) -> None:
        self.requests_total: int = 0
        self.requests_by_route: Counter[str] = Counter()
        self.cache_hits: int = 0
        self.cache_misses: int = 0
        self._latencies_ms: deque[float] = deque(maxlen=latency_window)

    def record_request(self, route: str, duration_ms: float) -> None:
        self.requests_total += 1
        self.requests_by_route[route] += 1
        self._latencies_ms.append(max(0.0, duration_ms))

    def record_cache_hit(self) -> None:
        self.cache_hits += 1

    def record_cache_miss(self) -> None:
        self.cache_misses += 1

    @property
    def cache_hit_rate(self) -> float:
        total = self.cache_hits + self.cache_misses
        if total == 0:
            return 0.0
        return round(self.cache_hits / total, 4)

    @property
    def avg_latency_ms(self) -> float:
        if not self._latencies_ms:
            return 0.0
        return round(sum(self._latencies_ms) / len(self._latencies_ms), 2)

    @property
    def p95_latency_ms(self) -> float:
        if not self._latencies_ms:
            return 0.0
        ordered = sorted(self._latencies_ms)
        idx = max(0, math.ceil(len(ordered) * 0.95) - 1)
        return round(ordered[idx], 2)
