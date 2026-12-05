#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

cd "${REPO_ROOT}"

echo "============================================================"
echo "[Gate 1/4] Backend tests + XPlat Code Coverage"
echo "============================================================"
dotnet test backend.Tests/WebMusic.Backend.Tests.csproj --collect:"XPlat Code Coverage"

echo
echo "============================================================"
echo "[Gate 2/4] V2 backend coverage threshold check"
echo "============================================================"
python3 scripts/ci/check_v2_coverage_gate.py --min-line 85 --min-class-line 75

echo
echo "============================================================"
echo "[Gate 3/4] NAS migration Python unittest suite"
echo "============================================================"
python3 -m unittest discover -s scripts/nas_migration -p "test_*.py" -v

echo
echo "============================================================"
echo "[Gate 4/4] Frontend ESLint (v2 touched files) + TypeScript/Vite build"
echo "============================================================"
# Note: full-project `npm run lint` has pre-existing errors in untouched legacy files,
# so we enforce zero errors and zero warnings across all v2-touched frontend files.
V2_FRONTEND_FILES=(
  "src/App.tsx"
  "src/components/Layout.tsx"
  "src/components/MobileTabBar.tsx"
  "src/components/CatalogExplorer.tsx"
  "src/components/TaxonomyTreeSidebar.tsx"
  "src/components/VirtualCollectionsPanel.tsx"
  "src/pages/CatalogPage.tsx"
  "src/services/catalog.ts"
)

(
  cd "${REPO_ROOT}/frontend"
  npx eslint --max-warnings 0 "${V2_FRONTEND_FILES[@]}"
  npm run build
)

echo
echo "============================================================"
echo "ALL V2 QUALITY GATES PASSED"
echo "============================================================"
