"""Run after mvn -Dtest=MetadataBenchmarkTest test. Requires tiktoken only for measurement."""
import json
from pathlib import Path

import tiktoken

encoding = tiktoken.get_encoding("cl100k_base")
events = [json.loads(line) for line in Path("target/metadata-benchmark.jsonl").read_text(encoding="utf8").splitlines()]
inventory = [event for event in events if event["tool"] in ("db_list_tables", "db_describe_table")]
search = [event for event in events if event["tool"] == "db_search_context"]
assert len(inventory) == 12 and len(search) == 101


def report(label, calls):
    texts = [json.dumps(event["response"], ensure_ascii=False, separators=(",", ":")) for event in calls]
    tokens = sum(len(encoding.encode_ordinary(text)) for text in texts)
    size = sum(len(text.encode("utf8")) for text in texts)
    ms = sum(event["durationMicros"] for event in calls) / 1000
    print(f"{label}: {len(calls)} calls, {size} bytes, {tokens} tokens, {ms} ms")
    return tokens


baseline = report("inventory", inventory)
optimized = report("search", search[:1])
reduction = 1 - optimized / baseline
p95 = sorted(event["durationMicros"] for event in search[1:])[94] / 1000
print(f"token reduction: {reduction:.2%}, warm P95: {p95} ms (100 calls)")
assert reduction >= 0.80 and p95 < 100
