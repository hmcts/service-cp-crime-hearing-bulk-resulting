"""Build a save-draft-result-v2 body the way the bulk service would (draft spike, 18 Dec 2026).

Input:  a template line in share form (what the bulk UI sends, see bulk-result-template.helper.ts),
        the hearing (get.hearing), the result definitions (referencedata), the hearing date and
        the draft version read (L).
Output: the draft body to POST, with version L + 1.

The template is made here from a UI-written draft (ui/<CODE>.json) by the same flattening the
bulk UI does (mapDraftResultPromptsToShareableResultPrompts), so A and B carry the same values.

Usage: python3 -I build_service_draft.py <CODE> <hearingId> <L>  > service/<CODE>.request.json
"""
import json
import sys
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent
HEARING_DATE = "2026-12-11"
LEVEL_TO_SHARE = {"C": "CASE", "D": "DEFENDANT", "O": "OFFENCE"}
SHARE_TO_LEVEL = {v: k for k, v in LEVEL_TO_SHARE.items()}


def flatten_prompt(p):
    """mapDraftResultPromptToShareableResultPrompt, for the prompt types used here."""
    if p["type"] in ("ADDRESS", "NAMEADDRESS"):
        return [q for part in p["value"] for q in flatten_prompt(part)]
    if p["type"] == "ONEOF":
        return flatten_prompt(p["value"])
    out = {"id": p["promptId"], "promptRef": p["promptRef"], "label": p["label"], "value": str(p["value"])}
    if p.get("welshValue"):
        out["welshValue"] = str(p["welshValue"])
    return [out]


def template_from_ui_draft(code, refdefs):
    ui = json.loads((HERE / "ui" / f"{code}.json").read_text())
    (line,) = ui["resultLines"].values()
    rd = refdefs[line["resultDefinitionId"]]
    return {
        "lineId": str(uuid.uuid4()),
        "resultDefinitionId": line["resultDefinitionId"],
        "shortCode": rd["shortCode"],  # the definition's short code, as the bulk UI's parsed result gives it
        "resultLabel": line["label"],
        "level": LEVEL_TO_SHARE[line["resultLevel"]],
        "category": line["category"],
        "nonStandaloneAncillaryResult": line["nonStandaloneAncillaryResult"],
        "prompts": [q for p in line["resultPrompts"] for q in flatten_prompt(p)],
    }


def typed_prompts(template_prompts, rd):
    """Rebuild the draft's typed prompts from the flat template prompts and the definition."""
    by_ref = {p["reference"]: p for p in rd["prompts"]}
    out, groups = [], {}
    for tp in template_prompts:
        d = by_ref[tp["promptRef"]]
        if d["type"] in ("ADDRESS", "NAMEADDRESS"):
            key = d["referenceDataKey"]
            if key not in groups:
                groups[key] = {"type": d["type"], "label": d["componentLabel"], "value": [],
                               "promptId": d["id"], "promptRef": key}
                out.append(groups[key])
            groups[key]["value"].append({"type": "TXT", "label": tp["label"], "value": tp["value"],
                                         "promptId": tp["id"], "promptRef": tp["promptRef"]})
        else:
            out.append({"type": d["type"], "label": tp["label"], "value": tp["value"],
                        "promptId": tp["id"], "promptRef": tp["promptRef"]})
    return out


def build(code, hearing_id, version_read):
    refdefs = {r["id"]: r for r in json.loads((HERE / "refdata-bulk-results.json").read_text())["resultDefinitions"]}
    t = template_from_ui_draft(code, refdefs)
    rd = refdefs[t["resultDefinitionId"]]
    hearing = json.loads((HERE / "hearings" / f"{hearing_id}.json").read_text())
    hearing = hearing.get("hearing", hearing)
    lines, relations = {}, []
    for case in hearing["prosecutionCases"]:
        for d in case["defendants"]:
            for o in d["offences"]:
                lid = str(uuid.uuid4())
                lines[lid] = {
                    "label": t["resultLabel"],
                    "valid": True,
                    "caseId": case["id"],
                    "category": t["category"],
                    "offenceId": o["id"],
                    "shortCode": t["shortCode"],
                    "defendantId": d["id"],
                    "orderedDate": HEARING_DATE,
                    "resultLevel": SHARE_TO_LEVEL[t["level"]],
                    "unscheduled": False,
                    "originalText": t["shortCode"],
                    "resultLineId": lid,
                    "resultPrompts": typed_prompts(t["prompts"], rd),
                    "isDeemedServed": False,
                    "unresolvedParts": [],
                    "masterDefendantId": d.get("masterDefendantId", d["id"]),
                    "resultDefinitionId": t["resultDefinitionId"],
                    "resultDefinitionGroup": rd["resultDefinitionGroup"],
                    "nonStandaloneAncillaryResult": t.get("nonStandaloneAncillaryResult", False),
                }
                relations.append({"ruleType": "standalone", "resultLineId": lid, "childResultLineIds": []})
    return {"template": t, "draft": {
        "version": version_read + 1,
        "hearingId": hearing_id,
        "hearingDay": HEARING_DATE,
        "relations": relations,
        "resultLines": lines,
        "shadowListedOffenceIds": [],
        "__metadata__": {"version": 1},
    }}


if __name__ == "__main__":
    print(json.dumps(build(sys.argv[1], sys.argv[2], int(sys.argv[3])), indent=1))
