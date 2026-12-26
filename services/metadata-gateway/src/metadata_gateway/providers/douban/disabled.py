from __future__ import annotations

from metadata_gateway.core.schemas import ProviderStatusSnapshot
from metadata_gateway.providers.base import ProviderUnconfiguredError
from metadata_gateway.providers.douban.base import DoubanProvider, DoubanSubjectData


class DisabledDoubanProvider(DoubanProvider):
    """Explicitly disabled Douban provider (cleanly degrades without making external requests)."""

    provider_name = "douban_disabled"

    @property
    def enabled(self) -> bool:
        return False

    @property
    def circuit_open(self) -> bool:
        return False

    async def get_subject(self, douban_id: str) -> DoubanSubjectData:
        raise ProviderUnconfiguredError("douban", "Douban provider is disabled by configuration.")

    def status_snapshot(self) -> ProviderStatusSnapshot:
        return ProviderStatusSnapshot(
            name=self.provider_name,
            enabled=False,
            configured=False,
            healthy=True,
            circuit_open=False,
            details={"mode": "disabled"},
        )
