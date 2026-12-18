"""Build a save-draft-result-v2 body the way the bulk service would, with child lines (draft spike follow-up, 18 Dec 2026).

v2 of build_service_draft.py. Adds:
- template lines with childLineIds (a parent and its child, e.g. AECB and its mandatory NHMC): one line per
  template line per offence, child ids remapped per offence, relations from the template's childLineIds;
- the child's ruleType from the parent definition's childResultDefinitions (referencedata notepad parse,
  refdata/AECB-notepad-parse.json; the by-ids query carries the same as resultDefinitionRules);
- typed prompts for BOOLEAN (template "true"/"false" -> JSON boolean) and ONEOF (the chosen prompt wrapped
  under the group's first prompt by sequence, as the hearing UI writes it);
- several offences and defendants.

The template is made from the case A UI draft (ui-multi/AECB.json) by the bulk UI's flattening
(mapDraftResultPromptsToShareableResultPrompts / toTemplateResultLine), using one offence's lines, plus the
childLineIds a parent would carry.

Usage: python3 -I build_service_draft_v2.py <hearingId> <hearingDay> <L> [--template-offence <offenceId>]
       > service-multi/AECB.built.json
"""
import argparse
import json
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent
LEVEL_TO_SHARE = {"C": "CASE", "D": "DEFENDANT", "O": "OFFENCE"}
SHARE_TO_LEVEL = {v: k for k, v in LEVEL_TO_SHARE.items()}

# Round flags (builder-fix loop; see README "Remaining tests"). Round 1 follows consumed-apis.md as written.
CHILD_VALID = False         # round 1 fix: the UI writes valid false on an unfilled child (case A); true opened the share gate
RELATIONS_PARENTS_FIRST = True   # round 1 fix: the UI writes all parents (offence order), then all children


def serialize(p_type, value):
    """serializeDraftResultPromptValue for the types used here (BOOLEAN -> String(value))."""
    if p_type == "BOOLEAN":
        return "true" if value is True else "false"
    return str(value)


def flatten_prompt(p):
    """mapDraftResultPromptToShareableResultPrompt."""
    if p["type"] in ("ADDRESS", "NAMEADDRESS"):
        return [q for part in p["value"] for q in flatten_prompt(part)]
    if p["type"] == "ONEOF":
        return flatten_prompt(p["value"])
    out = {"id": p["promptId"], "promptRef": p["promptRef"], "label": p["label"],
           "value": serialize(p["type"], p["value"])}
    if p.get("welshValue"):
        out["welshValue"] = str(p["welshValue"])
    return [out]


def load_refdata():
    defs = {d["id"]: d for d in json.loads((HERE / "refdata" / "AECB-NHMC-by-ids.json").read_text())["resultDefinitions"]}
    parse = json.loads((HERE / "refdata" / "AECB-notepad-parse.json").read_text())
    # child ruleType per parent definition id: notepad parse childResultDefinitions[] {code, ruleType}
    child_rules = {parse["resultDefinitionId"]: {c["code"]: c["ruleType"] for c in parse["childResultDefinitions"]}}
    return defs, child_rules


def template_from_ui_draft(defs, offence_id):
    """The template the bulk UI would send for AECB + NHMC: lines of one offence, parent first, with childLineIds."""
    ui = json.loads((HERE / "ui-multi" / "AECB.json").read_text())
    lines = {k: v for k, v in ui["resultLines"].items() if v["offenceId"] == offence_id}
    rel = {r["resultLineId"]: r for r in ui["relations"]}
    new_id = {k: str(uuid.uuid4()) for k in lines}
    parents = [k for k in lines if rel[k]["ruleType"] == "standalone"]
    order = [k2 for k in parents for k2 in [k] + rel[k]["childResultLineIds"]]
    out = []
    for k in order:
        l = lines[k]
        rd = defs[l["resultDefinitionId"]]
        t = {
            "lineId": new_id[k],
            "resultDefinitionId": l["resultDefinitionId"],
            "shortCode": rd["shortCode"],
            "resultLabel": l["label"],
            "level": LEVEL_TO_SHARE[l["resultLevel"]],
            "category": l["category"],
            "nonStandaloneAncillaryResult": l["nonStandaloneAncillaryResult"],
            "prompts": [q for p in l["resultPrompts"] for q in flatten_prompt(p)],
        }
        kids = rel[k]["childResultLineIds"]
        if kids:
            t["childLineIds"] = [new_id[c] for c in kids]
        out.append(t)
    return out


def typed_value(d_type, v):
    if d_type == "BOOLEAN":
        return v == "true"
    return v


def typed_prompts(template_prompts, rd):
    """Rebuild the draft's typed prompts from the flat template prompts and the definition."""
    by_ref = {p["reference"]: p for p in rd["prompts"]}
    oneof = sorted([p for p in rd["prompts"] if p.get("resultPromptRule") == "oneOf"], key=lambda p: p["sequence"])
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
            continue
        typed = {"type": d["type"], "label": tp["label"], "value": typed_value(d["type"], tp["value"]),
                 "promptId": tp["id"], "promptRef": tp["promptRef"]}
        if d.get("resultPromptRule") == "oneOf":
            head = oneof[0]
            typed = {"type": "ONEOF", "label": head["label"], "value": typed,
                     "promptId": head["id"], "promptRef": head["reference"]}
        out.append(typed)
    return out


def build(hearing_id, hearing_day, version_read, template_offence):
    defs, child_rules = load_refdata()
    template = template_from_ui_draft(defs, template_offence)
    t_by_id = {t["lineId"]: t for t in template}
    child_rule = {}
    for t in template:
        for c in t.get("childLineIds", []):
            child_rule[c] = child_rules[t["resultDefinitionId"]][t_by_id[c]["resultDefinitionId"]]
    hearing = json.loads((HERE / "hearings" / f"{hearing_id}.json").read_text())
    hearing = hearing.get("hearing", hearing)
    lines, rel_parents, rel_children, rel_flat = {}, [], [], []
    for case in hearing["prosecutionCases"]:
        for d in case["defendants"]:
            for o in d["offences"]:
                ids = {t["lineId"]: str(uuid.uuid4()) for t in template}
                for t in template:
                    rd = defs[t["resultDefinitionId"]]
                    lid = ids[t["lineId"]]
                    is_child = t["lineId"] in child_rule
                    lines[lid] = {
                        "label": t["resultLabel"],
                        "valid": True if not is_child else CHILD_VALID,
                        "caseId": case["id"],
                        "category": t["category"],
                        "offenceId": o["id"],
                        "shortCode": t["shortCode"],
                        "defendantId": d["id"],
                        "orderedDate": hearing_day,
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
                    r = {"ruleType": child_rule.get(t["lineId"], "standalone"), "resultLineId": lid,
                         "childResultLineIds": [ids[c] for c in t.get("childLineIds", [])]}
                    rel_flat.append(r)
                    (rel_children if is_child else rel_parents).append(r)
    relations = rel_parents + rel_children if RELATIONS_PARENTS_FIRST else rel_flat
    return {"template": template, "draft": {
        "version": version_read + 1,
        "hearingId": hearing_id,
        "hearingDay": hearing_day,
        "delegatedPowers": True,
        "relations": relations,
        "resultLines": lines,
        "shadowListedOffenceIds": [],
        "__metadata__": {"version": 1},
    }}


if __name__ == "__main__":
    a = argparse.ArgumentParser()
    a.add_argument("hearing_id")
    a.add_argument("hearing_day")
    a.add_argument("version_read", type=int)
    a.add_argument("--template-offence", default="1804bf8f-b572-4d83-8529-b021dbf0dafe",
                   help="case A offence whose lines make the template (default offence 2: 'Defendant to attend')")
    a.add_argument("--child-valid", choices=["true", "false"], help="override CHILD_VALID")
    a.add_argument("--parents-first", action="store_true", help="relations: all parents, then all children")
    x = a.parse_args()
    if x.child_valid:
        CHILD_VALID = x.child_valid == "true"
    if x.parents_first:
        RELATIONS_PARENTS_FIRST = True
    print(json.dumps(build(x.hearing_id, x.hearing_day, x.version_read, x.template_offence), indent=1))
