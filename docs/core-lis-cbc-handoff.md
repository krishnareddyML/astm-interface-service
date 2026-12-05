# Panel components, default results and analyzer flags: tasks

Date: 2026-12-03. Written after the lab (Dawn Webber) answered how a CBC is shown, resulted and
reported in the current system (Soft). It lists what each side has to do so that Infinity LIS
behaves the same way, and ends with a prompt for the Core LIS team's Claude Code.

Environment used for every check in this document: database `infinity-lis-shard-1`, tenant 1,
location 4, CBC = `TestCatalogID` 1643, Sysmex XN = instrument group 4, hematology workstation 18.

## 1. What the lab confirmed

| # | Rule | Source in Soft |
|---|---|---|
| 1 | The resulting screen shows **every** component of a panel, flattened through its sub-panels. CBC has 111 rows. | Resulting worklist |
| 2 | A row is filled from one of three sources: the analyzer (through the translation table), a tech observation, or a calculation. | Test set-up |
| 3 | A test with flag 15 gets its **default result** when the order is created (`.` for most tech rows, `0` for some). | Flag 15 "Autoresult (with default result)" |
| 4 | That default is verified at once when flag 13 is set, or when flag 13a is set and the value is still the default. | Flags 13 "Autoverify", 13a "Autoverify only if result is default" |
| 5 | A row is **not printed on the report** when flag 22 is set (`INSTR`, `SEGA`, `SEGM`), or when its value is still the default `.`. A `.` row prints once a tech changes it (`1+`, `LARGE`, `PRESENT`). | Flag 22 "Do not report" |
| 6 | The differential exists three times: `SEGA` analyzer value, `SEGM` manual count, `SEGR` reported value. Only `SEGR` is reported; it is filled by a calculation (`<<SEGR2>>`). A manual differential replaces the automated one. | Calculation field |
| 7 | `INSTR` defaults to `0`. Any analyzer flag, message or error sets it to `POSITIVE`, which means a slide scan or manual differential is needed. | Instrument interface |
| 8 | `INSTR` = `0`: all analyzer results verify automatically. | Lab answer 4 |
| 9 | `INSTR` = `POSITIVE`: CBC lines 1 to 11 (WBC to MPV) post and show `V`; the other analyzer rows show `P` until a tech verifies them. | Lab answer 6 |
| 10 | Some analyzer values pass through a calculation before they are reported. WBC: `@WBCI==0.0?"<0.1":(@WBCI>3080.0?">3080.0":@WBCI)`. | Calculation field |

Two decisions follow from this and replace what was agreed earlier:

- `LIS_OrderedTestComponents` stores **all** flattened components at order time. It stays the single
  list read by the Results screen scripts (64, 65) and by the ASTM procedures.
- The proposed `IsRequired` column is **dropped**. Rows that got a default are already verified, so
  they do not block completion.

## 2. What exists today

| Item | State |
|---|---|
| Component list of an order | Only orderable components are stored: `ComponentOverlapService.orderableComponents` filters `IsOrderable = 1`. A CBC order holds 3 components (HGB, HCT, PLT). |
| Effect on analyzer results | Test with tube 2000000147: analyzer sent 16 CBC values, 3 stored, 10 rejected as `NOT_ORDERED`, 3 `UNMAPPED` (PDW, P-LCR, PCT: correct, the lab does not use them). The line became `RESULTED` on 3 values. |
| Default results | `MST_INF_TestAttributes.DefaultResult` is loaded: 61 of the 111 CBC tests have `.`, 11 have `0`. A test can have one attribute row **per workstation** (PLT: 18 hematology, 47 LabCo, 57 billing), and the default can differ between them. |
| Test flags | `MST_INF_TestFlagDefinition` exists and holds 76 flags (21 panel, 55 test). `MST_INF_TestFlagMapping` exists but had **no rows** on 2026-12-03. The deployed tables have three columns more than `core-lis-cbc-handoff-test-flags.sql`: `ValueDomain` (`Y/N` or `Y/N/D`) on the definition, `WorkstationId` (nullable) and `FlagValue` (default `Y`) on the mapping. The database is the reference, not the file. |
| Post rule (rule 9) | Already loaded: `MST_INF_DestinationTestMapping.AllowAutoVerify` is true for WBC to MPV and NRBC%, false for the differential rows. |
| Analyzer flags | The ASTM server publishes them, labelled by `resultCategory`. `AstmResultService` (line 119) drops every record that is not `CLINICAL`, so they never reach the database. |
| Mapping of the positive flags | `DIFF`, `Count`, `MORPH` map to `DIFFP`, `COUNP`, `MORPO`. These codes are the lab's Soft translation table and stay. The Sysmex XN specification names the same items `Positive_Diff`, `Positive_Count`, `Positive_Morph`, and the lookup is an exact match on the name in the message, so the Soft codes alone would not match (task D8). |
| Calculations | `MST_INF_TestCatalog.CalculationFormula` holds 136 formulas in Soft syntax. WBC and `SEGR` have none, no `<<name>>` reference is loaded, and nothing evaluates formulas. |
| Coded values (Soft "Values" tab) | Already loaded in `MST_INF_TestCodedValues` (1,169 rows). Nothing to do now. |

## 3. Tasks: data owner (Krishna and the data team)

State checked in the database on 2026-12-03.

| # | Task | State |
|---|---|---|
| D1 | Default on PLT | **Closed, nothing to fix.** `REREH BILL` sits on the row of workstation 57 (Reunion Rehab Billing), which is inactive. The hematology row (workstation 18) is empty. Consequence for the code: read the default of the order's workstation (task C2). |
| D2 | Attribute rows for `COUNP`, `DIFFP`, `MORPO` | **Done.** Each has an active row with `.` for workstations 18 and 55. |
| D3 | `SMUDG` | Row 3519 is active with `.`. **Open:** `ResultEntryMode` is still empty; set it to `MANUAL_SLIDE` (a tech counts smudge cells on the slide, like `BAND` and `SEGM`). |
| D4 | Check the whole default load | Done by the data team. |
| D5 | Set `UpdatedAt` in load scripts | Agreed for the next load. |
| D6 | Create the flag tables | **Done**, with the extra columns named in section 2. |
| D7 | Load the flags | **Half done.** 76 definitions are loaded. `MST_INF_TestFlagMapping` has no rows: the checked flags per test are still to load. Phase 1 cannot be tested before that. |
| D8 | Mapping of the three positive flags | **Changed: keep the lab's rows.** Add three rows for instrument group 4 with the Sysmex names `Positive_Diff`, `Positive_Count`, `Positive_Morph`, pointing to `DIFFP`, `COUNP`, `MORPO`, with `IsDownloadEnabled = 0`. Set `IsDownloadEnabled = 0` on the three existing rows too: they are flags, not tests that can be ordered. After the first flagged message from the real analyzer, retire the rows whose name does not occur. |

Flag codes as loaded (the code asks for these, scope `TEST`):

| Soft flag (individual test) | `FlagCode` | `ValueDomain` |
|---|---|---|
| 13 Autoverify | `AUTOVERIFY` | `Y/N/D` |
| 13a Autoverify only if result is default | `AUTOVERIFY_IF_DEFAULT` | `Y/N/D` |
| 15 Autoresult (with default result) | `AUTORESULT_WITH_DEFAULT_RESULT` | `Y/N` |
| 22 Do not report | `DO_NOT_REPORT` | `Y/N` |
| 27 Report as '0' if result not entered | `REPORT_AS_0_IF_RESULT_IS_NOT_ENTERED` | `Y/N` |
| 34 Do not send to HIS | `DO_NOT_SEND_TO_HIS` | `Y/N` |

A flag is set for a test when an active mapping row has `FlagValue = 'Y'`. A row with a
`WorkstationId` applies to that workstation only and wins over a row without one. The meaning of
`D` for flags 13 and 13a must be stated by the data team before task C2 uses it.

Answers received from the lab on 2026-12-04, and what is still open:

| # | Question | Answer | Still open |
|---|---|---|---|
| 1 | Named formulas (`<<SEGR2>>`) | `<<SEGR2>>` is a canned message that holds the formula. Behaviour seen on one order: `SEGR` first held the automated value (88); when the tech set `MDIFP` to `PERFORMED`, `SEGR` was recalculated from the manual `SEGM` (86), and `SEGR` and the related differential rows were marked as corrected. | The text of the canned message `SEGR2` and of the other canned messages used as calculations. No export was given. |
| 2 | How `WBCI` is filled | Only general SoftLab documentation: `WBCI` is the unreported instrument value, and a calculation makes the reported WBC from it. Not confirmed for this lab; its translation table maps the analyzer's `WBC` to `WBC`. | The result history of one WBC in the live system. Until then, treat the WBC range limit as a rule on `WBC` itself. |
| 3 | What counts as an error | Errors found before measurement: insufficient volume and clotted sample return all results as zero; an unread barcode returns results under the specimen id `ER00000000`. | The example messages the lab mentions. Whether a suspect message with a low grade counts was not answered. |
| 4 | NRBC% | No lab-specific answer. The rule named is the `P` column of the translation table: `N` holds a result for manual verification. | Closed for us: `AllowAutoVerify` is the `P` column (`N` = false), and NRBC% has no `N`. |

Found while checking answer 4: the lab's translation table has 35 rows, the mapping of instrument
group 4 has 31. Missing: `IPF` to `IPFR`, `RET-HE` to `REHE`, and the cell saver rows `HCT` to
`CSHCT` and `HGB` to `CSHGB` (same analyzer name as the normal rows, so they need a rule of their
own). Data task D9: add `IPF` (hold, `P` = `N`) and `RET-HE`; ask the lab how the cell saver rows
are chosen.

## 4. Tasks: Core LIS (`infinity-lis-services`)

Phase 1 makes the screen and the stored data match the lab's CBC. Phase 2 adds the analyzer flag
behaviour. Phase 3 waits for the lab's answers.

### Phase 1: full component list and default results

| # | Task | Detail |
|---|---|---|
| C1 | Store all components at order entry | Expand the panel through sub-panels (`MST_INF_TestPanelComponents`, a component whose catalog row has `TestKind = 'Panel'` is expanded again) down to tests, and store every test in `LIS_OrderedTestComponents`. Remove the `IsOrderable = 1` filter for this list. Keep the display order of the panel master. |
| C2 | Write default results at order creation | For each stored component with flag `AUTORESULT_WITH_DEFAULT_RESULT`, write `DefaultResult` as its result, taken from the active `MST_INF_TestAttributes` row of the order's workstation (never from another workstation's row). Verify it at once when the test has `AUTOVERIFY`, or `AUTOVERIFY_IF_DEFAULT`. Store these rows with a result source of their own (for example `DEFAULT`), **not** `MANUAL`. |
| C3 | Backfill open orders | Add the missing components and their default results to orders that are not final. |
| C4 | Let the analyzer replace a default | `usp_ASTM_SaveInstrumentResult` must store an analyzer value over a default result. The rule "a manual value is not replaced by the analyzer" (`ResultSource = 'MANUAL'`) stays, and must not apply to default rows. |
| C5 | Line completion | A line is complete when every component is verified. Default rows count as done. Until phase 3 the reported rows (`SEGR`, `ANC`, `ASEGR` ...) stay empty, so a CBC will not complete on analyzer values alone: this is expected for now and must not be worked around. |
| C6 | Analyzer order contains only mapped tests | With 111 components, `usp_ASTM_GetSpecimenOrderForInstrument` and `OrderTranslation` must send only components with an active mapping for the analyzer that has `IsDownloadEnabled = 1`, and skip the rest without a warning. Verify with a CBC order. |
| C7 | Report | Skip a row when the test has `DO_NOT_REPORT`, or when its value still equals its default `.`. |
| C8 | Results screen | Scripts 64 and 65 show all components. Rows with a default show the value and the verified state from the start. |

### Phase 2: analyzer flags, `INSTR` and automatic verification

| # | Task | Detail |
|---|---|---|
| C9 | Pass flag records to the save procedure | In `AstmResultService.patientResult`, keep dropping `IMAGE`, `DISTRIBUTION`, `RESEARCH`, `SLIDE` and `OTHER`. Pass `JUDGEMENT`, `IP_ABNORMAL`, `IP_SUSPECT` and `ACTION_MESSAGE` on, with their category. |
| C10 | Store the positive flags | `Positive_Diff`, `Positive_Count`, `Positive_Morph` are stored as `PRESENT` on `DIFFP`, `COUNP`, `MORPO` through the mapping table (needs D8). Use the mapping only; do not hard-code either spelling of the names. |
| C11 | Set `INSTR` | Per result message: `POSITIVE` when a judgement record is present (`Positive_Diff`, `Positive_Morph`, `Positive_Count`, `Error_Func`, `Error_Result`): this is the analyzer's own decision and the main rule. As a safety net also when a clinical value is `----` or `++++`. Otherwise it stays `0`. An interpretive message or a `W` flag alone does not set it. Keep the conditions in one place: the lab may refine them (open question 3). |
| C12 | Verify automatically | `INSTR` = `0`: verify every analyzer result of the message. `INSTR` = `POSITIVE`: verify only results whose mapping has `AllowAutoVerify = 1`; the others are stored as posted, not verified. |
| C13 | Message log | A message with flags is not a warning. Keep `WARNING` for results that could not be stored. |

### Phase 3: after the lab answers

| # | Task |
|---|---|
| C14 | Fill the reported rows (`SEGR` and the others): the automated value at first; when `MDIFP` is set to `PERFORMED`, the manual value, and the row is marked as corrected if it had been reported. |
| C17 | Analyzer errors: a result message with an error judgement (`Error_Func`, `Error_Result`; every value is `----`) sets `INSTR` to `POSITIVE`, stores no value and verifies nothing. A message under specimen id `ER00000000` (barcode not read) is kept as unmatched and never filed on a patient. |
| C18 | Repeat run: the analyzer can send a second result message for the same tube (the lab's example: PLT repeated on the PLT-F channel, and the tech verifies the second value). A later analyzer value replaces an earlier analyzer value that is not yet verified; a verified value is not replaced silently. Under which name the PLT-F value arrives is open (ASTM task A5). |

What the lab's analyzer printouts (2026-12-04) show, as background for C11 and C17:

- The analyzer itself decides: a printout is headed **Positive** with `Diff.`, `Morph.`, `Count`
  (one or more), or **Error** with `Func.`, `Result`. A sample without these is negative, is not
  printed, and its results verify automatically. These are the judgement records of the message.
- Lines such as `#23: Perform slide review` or `#81: Review/verify results, follow SOP` are the
  lab's own rules on the analyzer. They arrive as rule number and name in the comment record
  (`commentRecords[].ruleReferences`) and tell the tech what to do; show them with the order.
- A `*` beside a value (MPV `13.4 *`) is low reliability: abnormal flag `W` in the message.
- Not every item on the printout is used by the LIS, so `UNMAPPED` items are normal.
| C15 | Evaluate calculations (WBC range limit, absolute counts), or load a reduced set of rules. |
| C16 | Partial release: report the verified top of the CBC while the differential waits for the slide. |

## 5. Tasks: ASTM server (`astm-interface-service`)

No code change is needed for phases 1 and 2: the server already publishes every record with its
category, value and abnormal flag.

| # | Task | State |
|---|---|---|
| A1 | Commit branch `astm-query-answer-expiry` (query answers expire after 120 s, order times converted from UTC, simulator automatic run with modes F and P) | Done and tested, not committed |
| A2 | Retest after phase 1 with simulator menu A, mode F | Waiting for Core LIS |
| A3 | Retest after phase 2 with simulator menu A, mode P (flagged sample) | Waiting for Core LIS |
| A4 | Compare the layout of the `Positive_...` records with a real analyzer message | Waiting for the analyzer |
| A5 | Find out how a repeat on the PLT-F channel arrives (item name, one message or two) and whether it needs a mapping row | Waiting for the analyzer or the raw message of such a run |

## 6. How to verify

Use a new tube with a CBC order, received in Core LIS, and the simulator of the ASTM repo
(menu **A**, see `sysmex-xn-simulator-test.md` section 6.3).

| Step | Expected |
|---|---|
| After order entry (phase 1) | 111 rows in `LIS_OrderedTestComponents`. Rows with flag 15 have their default; `INSTR` is `0`. |
| Mode F, clean sample (phase 1) | The analyzer order holds only mapped tests. Every mapped value is stored. Only PDW, P-LCR and PCT are `UNMAPPED`; nothing is `NOT_ORDERED`. |
| Mode F (phase 2) | `INSTR` stays `0`. All analyzer results are verified. |
| Mode P, flagged sample (phase 2) | `INSTR` is `POSITIVE`. `DIFFP` and `MORPO` are `PRESENT`. WBC to MPV are verified except `MPV` (value `----`); the differential rows are posted, not verified. |
| Report | No row with flag 22 and no row still at `.`. |

## 7. Prompt for the Core LIS team's Claude Code

Copy the block below. The two files of this hand-off must be available to it
(`core-lis-cbc-handoff.md` and `core-lis-cbc-handoff-test-flags.sql`).

```text
Read docs/core-lis-cbc-handoff.md (copied from the astm-interface-service repository) before
anything else. It records what the lab confirmed about panels, default results and analyzer flags,
and lists the tasks. Do the Core LIS tasks of section 4, phase 1 only (C1 to C8). Phases 2 and 3 come
later: read them so that phase 1 does not block them, but do not build them.

Context
- Repository: infinity-lis-services. Work on a new branch from origin/dev.
- The ASTM code is in package ai.imperium.infinitylis.astm; its procedures are in
  src/main/resources/db/astm/. The Results screen work (scripts 64, 65, backfill 55) is on
  feature/inlab-results-screen: check whether it is merged to dev and build on it, do not duplicate it.
- Check environment: database infinity-lis-shard-1, tenant 1, location 4, CBC = TestCatalogID 1643,
  Sysmex XN = instrument group 4.
- New tables MST_INF_TestFlagDefinition and MST_INF_TestFlagMapping and their procedures are in
  core-lis-cbc-handoff-test-flags.sql, but the deployed tables have extra columns (ValueDomain,
  WorkstationId, FlagValue): the database is the reference. Read flags through FlagCode (section 3
  lists the codes as loaded), never through an id or a description. Before coding, check that
  MST_INF_TestFlagMapping is loaded; if it is empty, say so and write the code against the schema.

Rules
- LIS_OrderedTestComponents is the one component list. Do not add an IsRequired column.
- A default result is not a manual result: give it its own result source so that the analyzer can
  replace it, and keep the existing rule that a manual value is not replaced by the analyzer.
- Until phase 3 the reported rows (SEGR, ANC ...) stay empty and a CBC does not complete on analyzer
  values alone. Do not work around this.
- Keep the INSTR conditions (task C11) in one place; the lab may still refine them.
- Database changes are SQL scripts in the repository, written to be safe to run twice. Do not run
  them against any database: the owner reviews and runs them. Never touch production.
- Do not change the JSON contract with the ASTM server (field names parameterName, dataValue,
  units, resultAbnormalFlags, resultStatus, resultCategory, dateTimeTestCompleted) or the
  ORDER_STATUS message.

Before you write code
- Read ComponentOverlapService (orderableComponents), AstmResultService (patientResult),
  OrderTranslation, 02_usp_ASTM_GetSpecimenOrderForInstrument.sql and
  03_usp_ASTM_SaveInstrumentResult.sql, and the order-entry code that fills LIS_OrderedTestComponents.
- Report anything in the hand-off that does not match the code or the database, and ask before
  deciding it yourself.

Deliver
- One commit per task group (order entry and defaults; save procedure and completion; report and
  screen; analyzer flags and INSTR), each with tests.
- A backfill script for open orders.
- A short note of what was done, what was left out and why, and the result of each check in
  section 6 that you could run.
```
