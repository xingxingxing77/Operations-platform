from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Iterator

import yaml
from fastapi.routing import APIRoute

MALL_AI_ROOT = Path(__file__).resolve().parents[1]
REPO_ROOT = MALL_AI_ROOT.parent
if str(MALL_AI_ROOT) not in sys.path:
    sys.path.insert(0, str(MALL_AI_ROOT))

from app.main import app  # noqa: E402


OPS_API = REPO_ROOT / "docs/api/ops-api.yaml"
SNAPSHOT = REPO_ROOT / "docs/api/mall-ai-api.paths.generated.txt"
ALLOWED_PREFIXES = ("/ops/", "/retrieval/", "/analysis/", "/text2sql/")
SYSTEM_ENDPOINTS = frozenset({("GET", "/health"), ("GET", "/ready")})
HTTP_METHODS = frozenset({"GET", "POST", "PUT", "PATCH", "DELETE"})
VALID_SERVICES = frozenset({"mall-admin", "mall-ai"})
PARAM_TOKEN = re.compile(r"\{[^}]+\}")
SNAPSHOT_HEADER = (
    "# generated from app.main.app.routes by tests/test_ops_api_projection.py\n"
    "# format: METHOD /path (parameter names preserved)\n"
)

RouteKey = tuple[str, str]


class UniqueKeyLoader(yaml.SafeLoader):
    pass


def _construct_unique_mapping(loader: UniqueKeyLoader, node: yaml.nodes.MappingNode,
                              deep: bool = False) -> dict:
    mapping: dict = {}
    for key_node, value_node in node.value:
        key = loader.construct_object(key_node, deep=deep)
        if key in mapping:
            raise ValueError(f"duplicate YAML key: {key!r}")
        mapping[key] = loader.construct_object(value_node, deep=deep)
    return mapping


UniqueKeyLoader.add_constructor(
    yaml.resolver.BaseResolver.DEFAULT_MAPPING_TAG,
    _construct_unique_mapping,
)


def _walk_api_routes(routes) -> Iterator[APIRoute]:
    for route in routes:
        if isinstance(route, APIRoute):
            yield route
            continue
        included = getattr(route, "original_router", None)
        if included is not None:
            yield from _walk_api_routes(included.routes)
            continue
        nested = getattr(route, "routes", None)
        if nested:
            yield from _walk_api_routes(nested)


def _fastapi_routes() -> set[RouteKey]:
    routes: set[RouteKey] = set()
    for route in _walk_api_routes(app.routes):
        for method in route.methods:
            key = (method.upper(), route.path)
            if key[0] in HTTP_METHODS:
                if key in routes:
                    raise AssertionError(f"duplicate FastAPI route: {key}")
                routes.add(key)
    return routes


def _business_routes() -> set[RouteKey]:
    routes = _fastapi_routes()
    unexpected = routes - SYSTEM_ENDPOINTS - {
        route for route in routes if route[1].startswith(ALLOWED_PREFIXES)
    }
    if unexpected:
        formatted = "\n".join(f"{method} {path}" for method, path in sorted(unexpected))
        raise AssertionError(f"FastAPI routes outside the A-P3 allowlist:\n{formatted}")
    return routes - SYSTEM_ENDPOINTS


def _shape(path: str) -> str:
    return PARAM_TOKEN.sub("{}", path)


def _snapshot_text() -> str:
    rows = sorted(_business_routes(), key=lambda item: (item[1], item[0]))
    return SNAPSHOT_HEADER + "".join(f"{method} {path}\n" for method, path in rows)


def _parse_snapshot(text: str) -> set[RouteKey]:
    routes: set[RouteKey] = set()
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        method, path = line.split(" ", 1)
        key = (method, path)
        if key in routes:
            raise AssertionError(f"duplicate snapshot route: {key}")
        routes.add(key)
    return routes


def _load_contract() -> dict:
    return yaml.load(OPS_API.read_text(encoding="utf-8"), Loader=UniqueKeyLoader)


def _yaml_routes(contract: dict) -> tuple[dict[str, str], set[RouteKey]]:
    paths = contract.get("paths")
    assert isinstance(paths, dict), "ops-api.yaml paths must be a mapping"
    owners: dict[str, str] = {}
    routes: set[RouteKey] = set()
    for path, item in paths.items():
        assert isinstance(path, str) and path.startswith("/"), f"invalid path key: {path!r}"
        assert isinstance(item, dict), f"path item must be a mapping: {path}"
        owner = item.get("x-mallops-service")
        assert owner in VALID_SERVICES, f"invalid or missing owner for {path}: {owner!r}"
        owners[path] = owner
        for method in item:
            if method.lower() in {value.lower() for value in HTTP_METHODS}:
                key = (method.upper(), path)
                assert key not in routes, f"duplicate YAML operation: {key}"
                routes.add(key)
    return owners, routes


def _route_signatures(routes: set[RouteKey]) -> set[tuple[str, str]]:
    return {(method, _shape(path)) for method, path in routes}


def test_fastapi_business_routes_are_allowlisted() -> None:
    all_routes = _fastapi_routes()
    business = _business_routes()
    assert all_routes - SYSTEM_ENDPOINTS == business
    assert len(business) == 19
    assert all(path.startswith(ALLOWED_PREFIXES) for _, path in business)


def test_snapshot_matches_fastapi_routes() -> None:
    committed = SNAPSHOT.read_text(encoding="utf-8")
    assert committed == _snapshot_text(), (
        "mall-ai route snapshot is stale; run "
        "python tests/test_ops_api_projection.py --write"
    )
    assert _parse_snapshot(committed) == _business_routes()
    assert len(_parse_snapshot(committed)) == 19


def test_yaml_owner_coverage_and_target_counts() -> None:
    owners, yaml_routes = _yaml_routes(_load_contract())
    assert len(owners) == 63
    assert len(yaml_routes) == 65
    assert sum(owner == "mall-admin" for owner in owners.values()) == 45
    assert sum(owner == "mall-ai" for owner in owners.values()) == 18

    ai_paths = {path for path, owner in owners.items() if owner == "mall-ai"}
    invalid = sorted(path for path in ai_paths if not path.startswith(ALLOWED_PREFIXES))
    assert not invalid, f"mall-ai paths outside the A-P3 allowlist: {invalid}"


def test_yaml_mall_ai_routes_equal_fastapi_business_routes() -> None:
    owners, yaml_routes = _yaml_routes(_load_contract())
    yaml_ai = {(method, path) for method, path in yaml_routes
               if owners[path] == "mall-ai"}
    python_routes = _business_routes()

    assert yaml_ai == python_routes
    assert _route_signatures(yaml_ai) == _route_signatures(python_routes)
    assert len({path for _, path in yaml_ai}) == 18
    assert len(yaml_ai) == 19


def _write_snapshot() -> None:
    SNAPSHOT.write_text(_snapshot_text(), encoding="utf-8", newline="\n")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--write",
        action="store_true",
        help="regenerate docs/api/mall-ai-api.paths.generated.txt",
    )
    args = parser.parse_args()
    if not args.write:
        parser.error("use --write to regenerate the route snapshot")
    _write_snapshot()
    print(f"wrote {SNAPSHOT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
