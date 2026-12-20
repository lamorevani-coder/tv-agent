"""Compatible module offers, never a remote instruction to activate them."""
import hashlib
import json
from pathlib import Path

CATALOG = Path(__file__).with_name("modules.json")


def offer(report, have=""):
    if not isinstance(report, dict) or report.get("module_api") != 1:
        return None
    engines = report.get("module_engines")
    api = report.get("api_level")
    apps = report.get("launchable_apps")
    if not isinstance(engines, list) or type(api) is not int or not isinstance(apps, list):
        return None
    installed = {app for app in apps if isinstance(app, str)}
    try:
        if CATALOG.stat().st_size > 65536:
            return None
        definitions = json.loads(CATALOG.read_text(encoding="utf-8"))
        if not isinstance(definitions, list) or len(definitions) > 24:
            return None
        available = []
        for item in definitions:
            if item["engine"] not in engines or api < item["min_api"]:
                continue
            if item["engine"] == "shelf":
                if "home" not in engines or not installed.intersection(item["packages"]):
                    continue
            available.append({k: v for k, v in item.items() if k != "min_api"})
        body = json.dumps(available, ensure_ascii=False, separators=(",", ":"), sort_keys=True)
        raw = body.encode()
        if len(raw) > 32768:
            return None
    except (OSError, ValueError, TypeError, KeyError, RecursionError):
        return None
    checksum = hashlib.sha256(raw).hexdigest()
    if checksum == have:
        return None
    return {"v": 1, "body": body, "sha256": checksum}
