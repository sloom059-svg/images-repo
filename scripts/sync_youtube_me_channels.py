#!/usr/bin/env python3
"""Apply approved additions and explicit removals, preserving unrelated live channels."""
import json
import re
import urllib.request
from pathlib import Path

SOURCE_URL = "https://raw.githubusercontent.com/sloom059-svg/nibras-catalog/main/youtube-me/channels.json"
TARGET = Path("curated-tv/channels.json")
REQUEST = urllib.request.Request(SOURCE_URL, headers={"User-Agent": "YouTube-Me-GitHub-Sync"})
with urllib.request.urlopen(REQUEST, timeout=25) as response:
    source = json.load(response)
live = json.loads(TARGET.read_text(encoding="utf-8"))
if not isinstance(source, dict) or not isinstance(source.get("channels"), list):
    raise ValueError("Refusing to sync malformed source")
if not isinstance(live.get("channels"), list):
    raise ValueError("Refusing to overwrite malformed live file")

removed_ids = source.get("removedChannelIds", [])
if not isinstance(removed_ids, list) or any(not isinstance(cid, str) or not re.fullmatch(r"UC[A-Za-z0-9_-]{22}", cid) for cid in removed_ids):
    raise ValueError("Refusing to sync malformed removal list")
removed_ids = set(removed_ids)
old_count = len(live["channels"])
live["channels"] = [c for c in live["channels"] if not isinstance(c, dict) or c.get("channelId") not in removed_ids]
removed = old_count - len(live["channels"])
known = {c.get("channelId") for c in live["channels"] if isinstance(c, dict)}
added = []
for entry in source["channels"]:
    if not isinstance(entry, dict):
        continue
    channel_id = str(entry.get("channelId", "")).strip()
    channel_name = str(entry.get("name", "")).strip()
    if not re.fullmatch(r"UC[A-Za-z0-9_-]{22}", channel_id):
        continue
    if not channel_name or len(channel_name) > 100 or channel_id in known or channel_id in removed_ids:
        continue
    live["channels"].append({"name": channel_name, "channelId": channel_id})
    known.add(channel_id)
    added.append(channel_name)

if added or removed:
    live["version"] = int(live.get("version", 0)) + 1
    TARGET.write_text(json.dumps(live, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Added {len(added)} channel(s), removed {removed} channel(s)")
else:
    print("No channel changes; live config unchanged")
