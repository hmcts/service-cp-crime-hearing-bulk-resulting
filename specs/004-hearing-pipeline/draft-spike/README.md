# Draft spike (FR-025): Manage Hearing and a bulk-written draft (STE-42, 18 Dec 2026)

**Result: passed.** Drafts written straight to hearing's `save-draft-result-v2`, the way the bulk
service writes them, load in Manage Hearing, rebuild the edit form, share and discard like drafts the
hearing UI wrote itself. The draft form is in `../contracts/consumed-apis.md` (Draft body, Draft line,
Draft prompts, Relations); the golden draft files for `DraftBuilderTest` are
`src/test/resources/draft/{WDN,NBWT,BWTD,BWTU,TEXT,ACNOTE}.json`.

Environment: STE-42, hearing day 2026-12-11, one magistrates' court, synthetic enforcement cases with
one defendant and one offence each, worked through as a test frontend user. This repository is
public: the courthouse name, address and email addresses in the prompt values, and the sharing
clerk's name and user id, have since been replaced with synthetic values in every file here and in
the golden draft files; ids, labels, types and the result definitions are as read.

## What was done

| Step | How | Evidence |
|---|---|---|
| A: UI drafts | WDN, NBWT, BWTD, BWTU, TEXT, ACNOTE entered in Manage Hearing on six hearings, prompts filled, saved as drafts (not shared) | `ui/<CODE>.json` (read back with `get-draft-result-v2`) |
| B: service-style drafts | `build_service_draft.py`: a share-form template made from the A draft by the bulk UI's flattening (`mapDraftResultPromptsToShareableResultPrompts`), rebuilt into a draft from the template, `get.hearing` and the result definitions (`refdata-bulk-results.json`), POSTed to `save-draft-result-v2` on six other hearings at version L + 1 = 1 | `service/<CODE>.json` (read back) |
| Diff | ids normalised | `diff-ui-vs-service.txt` |
| Load | All six B drafts opened in Manage Hearing: result, label and every prompt value shown, "Save and continue" enabled; BWTD's edit form rebuilt every field (date, courthouse address parts, enforcer code) | screenshots in the session |
| Finish | WDN B: presence "Not present", "Share with relevant parties". Shared on 18 Dec 2026; the shared line keeps the `resultLineId` the builder wrote | `checks/WDN-B-share-result.json`, `checks/WDN-B-draft-after-share.json` |
| Discard | TEXT B: "Delete" on the result. Hearing keeps the draft at version 2 with `resultLines` `{}` | `checks/TEXT-B-draft-after-delete.json` |

## A vs B

Only `version` (the UI saves twice when a result is first entered) and the case of `shortCode` and
`originalText` (the UI writes what the clerk typed, `wdn`; the builder writes the template's `WDN`,
which loads and shares unchanged). Every other field, including the typed prompt structure, is equal.

## Golden draft files

`make_golden_drafts.py` makes `src/test/resources/draft/*.json` from `ui/<CODE>.json`: the stored
template line (share form, as 003 stores it), the trimmed result definition and the save body. Ids
follow the share golden files (`PipelineFixtures` BULK and HEARING; the share test's case, defendant,
master defendant and offence), hearing date 2026-12-01, L = 0, the line id from `ResultLineIds`.
Definitions, labels, prompt ids, types and values are the real STE-42 ones, so each body equals the
UI's draft but for ids, `version`, short-code case and `delegatedPowers` (below).

Parent and child lines: `ui/AECB-NHMC-parent-child.json` is a UI-written draft with AECB and its
mandatory child NHMC (`relations`: parent `standalone` listing the child; child `mandatory`). The
bulk screen sends no child lines today, so no golden file has one.

## Delegated powers

The hearing UI keeps the "Delegated powers activity" choice as a top-level `delegatedPowers` boolean
on the draft (`draft-result-builder.service.ts`, `setDelegatedPowers`) and, when the clerk shares,
adds `delegatedPowers` = the clerk to each line only when it is true. Bulk always shares with
delegated powers (FR-023), so its draft carries `"delegatedPowers": true` and the golden files do too.
The A drafts were made with delegated powers not in use, so a follow-up the same day checked it:
- The select has two options, "Delegated powers not in use" and "Delegated powers in use". Choosing
  "in use" on an unshared draft asks for nothing more and writes only `"delegatedPowers": true` at the
  top level, with no change to the lines (`ui-delegated/WDN.json` against `ui/WDN.json`).
- The NBWT B draft re-saved with `"delegatedPowers": true` (`service-delegated/NBWT.json`) loads with
  the select on "in use". Shared from Manage Hearing, its line carries `delegatedPowers` with the
  sharing clerk's `userId`, `firstName` and `lastName`, and keeps bulk's `resultLineId`
  (`checks/NBWT-B-delegated-share-result.json`).
- The name on the share comes from the user who clicks share, not from the draft's author.

## Findings for the owner

1. After the clerk deletes bulk's result, hearing holds an empty draft at a higher version. Decided
   18 Dec 2026: an empty draft counts as no draft, keeping its version for the next save (plan.md,
   Draft rule).
2. Opening a draft in Manage Hearing does not rewrite it (drafts only opened stayed at version 1).
3. The share keeps bulk's `resultLineId`.

## Not covered

Child lines from the bulk screen, hearings with more than one offence or defendant, prompt types
other than TXT, DATE, FIXL and NAMEADDRESS, and a draft written by one user and opened by another
(the B drafts were saved under the same user who opened them). `build_service_draft.py` also reads
the hearings' `get.hearing` answers, which are not kept here.
