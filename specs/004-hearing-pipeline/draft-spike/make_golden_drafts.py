"""Golden draft files for 004's DraftBuilderTest, from the STE-42 draft spike (18 Dec 2026).

Each file: {"template": [stored template line], "definitions": [trimmed result definition],
"body": save-draft-result-v2 body}. Ids follow the share golden files' synthetic convention
(PipelineFixtures BULK/HEARING, ShareLineBuilderTest CASE/DEFENDANT/MASTER/OFFENCE), ordered date
2026-12-01, version read L = 0. Definitions, labels, prompts and values are the real ones the hearing
UI wrote (ui/<CODE>.json) on STE-42.

Usage: python3 -I make_golden_drafts.py <out-dir>
"""
import hashlib
import json
import sys
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent
BULK = "b0000000-0000-4000-8000-000000000001"
HEARING = "a0000000-0000-4000-8000-000000000001"
CASE = "c0000000-0000-4000-8000-000000000001"
DEFENDANT = "d0000000-0000-4000-8000-000000000001"
MASTER = "d1000000-0000-4000-8000-000000000001"
OFFENCE = "f0000000-0000-4000-8000-000000000001"
TEMPLATE_LINE = "10000000-0000-4000-8000-000000000001"
ORDERED = "2026-12-01"
LEVEL_TO_SHARE = {"C": "CASE", "D": "DEFENDANT", "O": "OFFENCE"}
DEF_PROMPT_FIELDS = ("id", "reference", "label", "type", "referenceDataKey", "componentLabel")


def line_id(index):
    """ResultLineIds.lineId: UUID.nameUUIDFromBytes (type 3)."""
    raw = f"bulkresulting:{BULK}:{HEARING}:{OFFENCE}:{index}"
    h = bytearray(hashlib.md5(raw.encode()).digest())
    h[6] = (h[6] & 0x0F) | 0x30
    h[8] = (h[8] & 0x3F) | 0x80
    return str(uuid.UUID(bytes=bytes(h)))


def flatten(p):
    if p["type"] in ("ADDRESS", "NAMEADDRESS"):
        return [q for part in p["value"] for q in flatten(part)]
    if p["type"] == "ONEOF":
        return flatten(p["value"])
    return [{"id": p["promptId"], "promptRef": p["promptRef"], "label": p["label"], "value": str(p["value"])}]


def main(out):
    defs = {d["id"]: d for d in json.loads((HERE / "refdata-bulk-results.json").read_text())["resultDefinitions"]}
    out.mkdir(parents=True, exist_ok=True)
    for code in ["WDN", "NBWT", "BWTD", "BWTU", "TEXT", "ACNOTE"]:
        ui = json.loads((HERE / "ui" / f"{code}.json").read_text())
        (ui_line,) = ui["resultLines"].values()
        d = defs[ui_line["resultDefinitionId"]]
        template = {
            "lineId": TEMPLATE_LINE,
            "childLineIds": [],
            "resultDefinitionId": d["id"],
            "shortCode": d["shortCode"],
            "resultLabel": ui_line["label"],
            "level": LEVEL_TO_SHARE[ui_line["resultLevel"]],
            "category": ui_line["category"],
            "nonStandaloneAncillaryResult": ui_line["nonStandaloneAncillaryResult"],
            "prompts": [q for p in ui_line["resultPrompts"] for q in flatten(p)],
        }
        definition = {
            "id": d["id"],
            "shortCode": d["shortCode"],
            "resultDefinitionGroup": d["resultDefinitionGroup"],
            "prompts": [{k: p[k] for k in DEF_PROMPT_FIELDS if k in p} for p in d["prompts"]],
        }
        lid = line_id(0)
        body_line = dict(ui_line)
        body_line.update({
            "caseId": CASE, "defendantId": DEFENDANT, "masterDefendantId": MASTER, "offenceId": OFFENCE,
            "resultLineId": lid, "orderedDate": ORDERED,
            "shortCode": d["shortCode"], "originalText": d["shortCode"],
        })
        body = {
            "version": 1,
            "hearingId": HEARING,
            "hearingDay": ORDERED,
            "delegatedPowers": True,
            "relations": [{"ruleType": "standalone", "resultLineId": lid, "childResultLineIds": []}],
            "resultLines": {lid: body_line},
            "shadowListedOffenceIds": [],
            "__metadata__": {"version": 1},
        }
        (out / f"{code}.json").write_text(json.dumps(
            {"template": [template], "definitions": [definition], "body": body}, indent=2, ensure_ascii=False) + "\n")
        print(code, lid)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
