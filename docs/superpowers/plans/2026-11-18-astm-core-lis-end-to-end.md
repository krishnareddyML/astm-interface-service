# ASTM ↔ Core LIS End-to-End Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A tube labelled in Core LIS and set "in lab" is loaded on an ASTM analyzer. The analyzer asks for its tests, gets them translated to its own codes, and runs them. Its results land in Core LIS result tables, ready for verification in the UI. Every message in and out is kept in the ASTM database.

**Architecture:** Two projects talk only through RabbitMQ (vhost `infinity-lis-<env>`).

- `astm-interface-service` stays protocol-only. It does framing, the drivers, its own audit database `infinity-lis-astm-<env>`, and JSON in and out. It knows nothing about tenants, panels or LIS codes.
- `infinity-lis-services` (branch `astm-config`) gets a dedicated package `ai.imperium.infinitylis.astm`. That package:
  - resolves the instrument to its tenant, location and instrument ID;
  - answers queries by finding the tube from its barcode, expanding panels into components and translating them to analyzer codes;
  - publishes orders;
  - ingests results by translating analyzer codes back to LIS tests, storing them and moving statuses forward;
  - follows the conventions of `OrderEventConsumerV2`: context first, audit to `INTF_*Staging`, rethrow to reach the DLQ, a DLQ listener, and `LocationContextHolder.clear()` in `finally`.

**Tech Stack:**
- ASTM: Java 8 source level, Spring Boot 2.7, Spring AMQP, JDBC, SQL Server.
- Core LIS: Java 25, Spring Boot 3.5.7, Spring AMQP, raw JDBC with stored procedures, master and shard SQL Server databases.

**Spec:** this conversation's agreed flow; `docs/architecture.html` (ASTM side); `docs/sysmex-xn-integration.md` sections 2–3 (JSON contract); Core LIS `CLAUDE.md`.

---

## The complete flow (target)

```
1  Core LIS   order received → grouped → tubes minted (LIS_Specimens.SpecimenBarcode, "2-series")
              → labels printed → tubes received → status IN_LAB                          [exists]
2  Analyzer   reads the barcode → ASTM Q record → astm-server
3  astm-server  saves the inbound row (AnalyzerInboundMessages) → publishes QUERY
              lis.inbound.x / queries.instrument.astm → lis.queries.instrument.inbound.q   [NEW lane]
4  Core LIS   AstmQueryConsumer: instrumentName → tenant/location/instrumentId (config map)
              → audit INTF_InboundMessageStaging
              → barcode → specimen → ordered tests (only this instrument's, not cancelled or resulted)
              → panel → components (LIS_OrderedTestComponents, already flattened at grouping)
              → component → analyzer code (translation table) → order JSON
              → publish lis.outbound.x / orders.instrument.astm.worklist (publisher confirm)
              → audit INTF_OutboundMessageStaging
              No tests or unknown barcode → still reply, with reportTypes "Y"
5  astm-server  consumes the order → AnalyzerOutboundOrders (JSON + built ASTM text)
              → driver builds H/P/C/O/L → sends to the analyzer → SUCCESS, or retry, then FAILED
6  Analyzer   runs the tests → R records → astm-server → inbound row → publishes
              RESULT    lis.inbound.x / results.instrument.astm     → lis.results.instrument.inbound.q
              QC_RESULT lis.inbound.x / results.instrument.astm.qc  → same queue (decided: 2 lanes only)
7  Core LIS   AstmResultConsumer: audit → skip duplicates by AMQP messageId
              → analyzer code → LIS component (reverse translation)
              → barcode + component → OrderedTestID → insert result rows (unverified, rerun-safe)
              → ordered test RESULTED, order queue AWAITING_VERIFICATION
              QC_RESULT → QC store only, never patient filing
8  Core LIS UI  AWAITING_VERIFICATION queue → result detail API → verify
              → existing hook ResultVerifiedRules.onResultVerified                           [exists]
```

Steps you did not list that the plan covers:
- Mapping `instrumentName` to tenant and location.
- Restricting the reply to the tests routed to this instrument.
- Replying when there is no order.
- Handling unmapped codes.
- Answering within the query timeout.
- Duplicate deliveries.
- Reruns (`actionCode A`).
- Keeping QC out of patient results.
- HL7 results arriving on the same results queue.
- Telling Core LIS when an order could not be delivered.
- Saving the outbound ASTM text.
- Monitoring the DLQs.

## Decisions already made (do not reopen)

- Two inbound lanes only. Results (patient and QC) go to `lis.results.instrument.inbound.q`. Queries go to the new `lis.queries.instrument.inbound.q`. ASTM stops using `lis.qc.instrument.inbound.q`; QC is told apart by `messageType = QC_RESULT`.
- One order queue, `lis.orders.instrument.astm.outbound.q`, keyed by the JSON `instrumentName`.
- Translation (panel → components → analyzer codes, and back) happens in Core LIS. astm-server only ever sees analyzer codes.
- ASTM keeps its own database `infinity-lis-astm-<env>` with tables `AnalyzerInboundMessages` and `AnalyzerOutboundOrders`.
- Core LIS work goes on branch `astm-config`, in package `ai.imperium.infinitylis.astm`.

## What I need from you (blocking items marked ●)

| # | Needed | Why |
|---|---|---|
| ● N1 | **Which table is "the translation table"**: `instrumenttestmappings` / `InstrumentTestMapping` (InstrumentTestCode ↔ TestCatalogId) or `MST_INF_DestinationTestMapping` (InstrumentId, DestinationTestCode, OrderedCode, ReportedCode)? Send its DDL and two example rows for the Sysmex. | Order and result translation both use it |
| ● N2 | **DDL of the result tables.** The view `dbo.vw_RBS_VerifiedResult` exists, so a result table exists. Send the CREATE TABLE of that table and of the view. Also say whether a results-entry stored procedure already exists in the DB. | Phase 5 writes into it |
| ● N3 | **DDL or definitions** of `LIS_Specimens`, `LIS_SpecimenTestLink`, `LIS_OrderedTests`, `LIS_OrderedTestComponents`, `LIS_LabOrders`, `HIM_Patient` (or the 4–5 order tables you mentioned), plus the ListElement values for the specimen and ordered-test statuses (IN_LAB, RESULTED). Alternatively, give me read access to the shard DB for this session. | The barcode lookup stored procedure |
| ● N4 | The `mst_inf_instruments` row for the Sysmex XN (and ORTHO VISION): InstrumentID, InstrumentCode, TenantId, LocationId. | The config map `instrumentName` → instrument |
| N5 | Which test statuses make a tube "queryable": only `IN_LAB`/`RECEIVED`, or also `COLLECTED`? | Query filter |
| N6 | Your QC decision for now: store QC in a QC table (DDL?), or only audit it in staging until the QC engine exists? | Phase 5, task C8 |
| N7 | How SQL scripts reach the DB. The stored procedure sources are not in the repo ("DB Scripts/order-management/NN"). Should new stored procedures go into `infinity-lis-services/src/main/resources/db/astm/` for you to run? | Delivery of the stored procedures |
| N8 | Permission to run the updated topology script on 192.168.20.254 (adds one queue and its DLQ). | Phase 1 |

## Global constraints

- RabbitMQ vhost `infinity-lis-dev` / `infinity-lis-stage` / `infinity-lis-prod`. Core LIS prod currently says `lis`, which must become `infinity-lis-prod`.
- Apps never declare topology (`declare-topology: false`; the app users have `configure = '^$'`). Only the topology script creates queues.
- Routing keys:

  | Key | Use |
  |---|---|
  | `results.instrument.astm` | patient results |
  | `results.instrument.astm.qc` | QC results |
  | `queries.instrument.astm` | queries |
  | `orders.instrument.astm.worklist` | orders |
  | `orders.instrument.astm.cancel` | cancels |

- Order and result JSON is the existing `AstmMessage` shape, with camelCase properties and dates as `yyyyMMddHHmmss`. Unknown properties are ignored by astm-server (`@JsonIgnoreProperties(ignoreUnknown = true)`), so Core LIS may add a `lisContext` object for tracing.
- `instrumentName` must equal astm-server's `lis.instruments[].name` exactly (`SysmexXN`, `OrthoVision`).
- Sysmex order rules: `specimenId` is the plain barcode (the driver pads it to 22). `universalTestId` holds analyzer codes separated by `\`. `reportTypes` is `Q` when there are tests and `Y` when there are none. `rackNumber`, `rackPosition` and `sampleNumberAttribute` are echoed from the query.
- No passwords in either repo. Both apps read them from the environment.
- astm-server: every flow, queue or table change updates `docs/architecture.html` in the same commit (enforced by `ArchitectureDocTest`), and every table change updates `db/astm-schema.sql` (enforced by `SchemaScriptTest`).

## Review focus

1. **Barcode with tests for two analyzers.** Tubes are split per workstation, but a panel can still map to codes for more than one instrument. The reply must contain only codes mapped to the querying instrument; the rest stay pending. Test in C4.
2. **Component with no mapping for this instrument.** Leave it out of the order, write a warning to staging (`ProcessingStatus = 'WARNING'`), and never fail the whole reply. Test in C4.
3. **The same result delivered twice** (redelivery or an astm `RETRY_` resend). This must not create a second result row. Key: AMQP `messageId` plus a unique index on staging. Test in C6.
4. **A rerun or reflex result** (`actionCode A`, or a second R for the same code). Store it as a new result version and never overwrite a verified value. Test in C6.
5. **An HL7 (Mirth) message on the shared results queue.** Do not drop it and do not DLQ it. Stage it as `PENDING_HANDLER`, then ack. Test in C6.

---

## Phase 1 — RabbitMQ topology (Core LIS repo, branch `astm-config`)

### Task T1: Query lane in the platform topology script

**Files:**
- Modify: `infinity-lis-services/src/main/resources/rabbitmq/infinity-lis-rabbitmq-topology.ps1`. It is currently untracked, so add it to git.

- [ ] **Step 1:** Add to `$Queues`: `@{ Name = "lis.queries.instrument.inbound.q"; Exchange = "lis.inbound.x"; Key = "queries.instrument.#" }`. Update the header count (8 work queues and 8 DLQs) and the routing reference comments: QC from ASTM now goes to the results lane (`results.instrument.astm.qc`); `qc.instrument.#` stays for HL7.
- [ ] **Step 2:** The `lis-services` user's read and write rules (`^lis\..*`) already cover the new queue. The `astm-server` user needs no change.
- [ ] **Step 3 (needs N8):** Run the script against 192.168.20.254 with `-Env dev`. Verify through the management API that `lis.queries.instrument.inbound.q` and its `.dlq` exist and are bound to `queries.instrument.#`.
- [ ] **Step 4:** Commit `rabbitmq: add instrument query lane; ASTM QC uses results lane`.

---

## Phase 2 — astm-server (this repo)

### Task A1: Two inbound lanes in config

**Files:**
- Modify: `astm-server/src/main/resources/application-{local,dev,staging,prod}.yml`: `qcRoutingKey: results.instrument.astm.qc` and `queryRoutingKey: queries.instrument.astm` for both instruments.
- Modify: `astm-server/src/test/java/com/lis/astm/server/messaging/MessagingRoutingTest.java`
- Modify: `docs/architecture.html` (sections 2, 8, 9, 11, 17; RabbitMQ table and SVG labels), `CLAUDE.md` (RabbitMQ table), `docs/sysmex-xn-integration.md` §2, `docs/sysmex-xn-simulator-test.md`

- [ ] **Step 1:** Change the `routingKeyDependsOnMessageType` expectations to `QC_RESULT → results.instrument.astm.qc`, `RETRY_QC_RESULT → results.instrument.astm.qc` and `QUERY → queries.instrument.astm`. Run `mvn -q -pl astm-server -am test -Dtest=MessagingRoutingTest`; expect it to FAIL.
- [ ] **Step 2:** Update the four profiles. Run the full `mvn -B verify`; expect PASS. `ArchitectureDocTest` fails until the page names the new keys and queue; update the page.
- [ ] **Step 3:** Commit `Route QC to the results lane and queries to the query lane`.

### Task A2: AMQP properties Core LIS can rely on

**Files:**
- Modify: `astm-server/src/main/java/com/lis/astm/server/messaging/ResultQueuePublisher.java` (`createHeaderPostProcessor` and `publishResult`). It needs the inbound row's `MessageId`, so pass `ServerMessage.messageId` in through a new overload `publishResult(Long id, String messageId, AstmMessage msg)`. Keep the old signature delegating with `null` until callers move.
- Modify callers: `InstrumentConnectionHandler` and `ServerMessageRetryService`
- Test: `MessagingRoutingTest`

**Interfaces:**
- Produces, on every published message:
  - `MessageProperties.messageId` = the `AnalyzerInboundMessages.MessageId` UUID. A retry sends the same ID, so Core LIS can drop duplicates.
  - `contentType = application/json`
  - headers `source = "ASTM"`, `contractVersion = 1`, `instrumentName`, `messageType`, `resultCount`, `orderCount`, `timestamp`

- [ ] **Step 1:** Write the test `publishedMessageCarriesIdAndSource`. Capture the `MessagePostProcessor`, apply it to a blank `Message`, and assert `getMessageId()` equals `"m-1"`, header `source` equals `"ASTM"`, and `contentType` equals `"application/json"`. Run it; expect FAIL.
- [ ] **Step 2:** Implement it, and update the callers so the retry path passes the stored `MessageId`. Run it; expect PASS.
- [ ] **Step 3:** Document the properties in `docs/architecture.html` §13 and `sysmex-xn-integration.md` §2. Commit.

### Task A3: Save in/out messages completely

**Files:**
- Modify: `astm-server/src/main/java/com/lis/astm/server/repository/ServerMessageRepository.java` (`update`): also write `ParsedJsonMessage`, which today is accepted by `markAsProcessed` but dropped.
- Modify: `astm-server/src/main/resources/db/astm-schema.sql`: add `RawMessage VARCHAR(MAX) NULL` and `SentAt DATETIME NULL` to `AnalyzerOutboundOrders`, with an `ALTER TABLE … ADD` block guarded by `COL_LENGTH` for databases that already exist.
- Modify: `OrderMessage` model, `OrderMessageRepository` (row mapper and update), and `InstrumentConnectionHandler` (around line 146, where `driver.build(message)` produces `rawMessage`): store the built ASTM text and `SentAt` when the analyzer accepts it.
- Test: `SchemaScriptTest` (auto-checks the new columns), `InstrumentConnectionHandlerTest`, and a new `OrderMessageRepository` mapper test if needed.

- [ ] **Step 1:** Add the assertion to `InstrumentConnectionHandlerTest`: after a successful send, the stored order carries a `rawMessage` that starts with `"H|\\^&"` and a non-null `sentAt`. Run it; expect FAIL.
- [ ] **Step 2:** Implement it. Run `mvn -B verify`; expect PASS, including `SchemaScriptTest`.
- [ ] **Step 3:** Give the user the ALTER statement to run on `infinity-lis-astm-dev`. Update `docs/architecture.html` §12. Commit.

### Task A4: Tell Core LIS when an order cannot be delivered (optional; recommend yes)

This needs a decision, because it adds a message type to the results lane:

| Item | Value |
|---|---|
| `messageType` | `ORDER_STATUS` |
| Routing key | `results.instrument.astm.status` (already matched by `results.instrument.#`) |
| Body | `{instrumentName, specimenId, orderMessageId, status: SUCCESS\|FAILED, error}` |
| When published | when an order ends `FAILED`, and optionally on `SUCCESS` |

It reuses the existing two lanes and needs no new queue. Implement it only if you say yes. The tests would mirror A2.

### Task A5: E2E simulator case

**Files:**
- Create: `instrument-simulator/src/main/resources/sysmex-xn-e2e.json`: a query for a real barcode from the dev shard (needs N3 or one barcode from you), then the results for the tests Core LIS returns.
- Modify: `docs/sysmex-xn-simulator-test.md`: add an "End to end with Core LIS" section with the expected rows in each table.

---

## Phase 3 — Core LIS foundation: package `ai.imperium.infinitylis.astm`

```
astm/
  config/   AstmProperties (prefix lis.astm), AstmInstrumentRef, AstmRabbitConfig
  context/  AstmContextResolver        instrumentName -> tenant/location/instrumentId; sets LocationContextHolder
  model/    AstmMessageDto, PatientDto, OrderRecordDto, ResultRecordDto, QueryRecordDto  (mirror of astm-model JSON)
  staging/  AstmStagingRepository      INTF_InboundMessageStaging / INTF_OutboundMessageStaging
  query/    AstmQueryConsumer, AstmQueryService, AstmOrderLookupRepository, OrderTranslation
  order/    AstmOrderPublisher         lis.outbound.x / orders.instrument.astm.worklist, publisher confirms
  result/   AstmResultConsumer, AstmResultService, AstmResultRepository
  api/      AstmResultController       /shard/astm/... (results for verification, message trace)
resources/db/astm/  NN_usp_ASTM_*.sql  (new stored procedures, run by you; see N7)
```

### Task C1: Configuration and instrument context

**Files:**
- Create: `astm/config/AstmProperties.java`, a `@ConfigurationProperties("lis.astm")` with `Map<String, AstmInstrumentRef> instruments`. `AstmInstrumentRef` holds `tenantId`, `locationId` and `instrumentCode`.
- Create: `astm/context/AstmContextResolver.java`
- Modify: `application-{local,dev,staging,prod}.yml`, for example:

  ```yaml
  lis.astm:
    instruments:
      SysmexXN:
        tenantId: 1
        locationId: 4
        instrumentCode: <N4>
  ```

  Also set prod `spring.rabbitmq.virtual-host: infinity-lis-prod`.
- Test: `src/test/java/.../astm/context/AstmContextResolverTest.java`

**Interfaces:**
- Produces: `AstmContext resolveAndSet(String instrumentName)`, returning the record `AstmContext(int tenantId, int locationId, int instrumentId, String instrumentCode)`. It sets `LocationContextHolder` the way `Hl7ContextResolver` does. An unknown name throws `AstmRoutingException`, which leads to the DLQ. The `instrumentId` is resolved with `LabInstrumentRepository.finByLabInstrumentCode(code, tenantId, locationId)` and cached.

- [ ] **Step 1:** Write the tests `resolvesConfiguredInstrumentAndSetsShardContext` and `unknownInstrumentThrows` (assert the composite key `TID-1_LOC-4`). Run them; expect FAIL.
- [ ] **Step 2:** Implement it. Run; expect PASS. Commit.

### Task C2: Staging and audit, plus the publisher

**Files:**
- Create: `astm/staging/AstmStagingRepository.java`. It writes `INTF_InboundMessageStaging` (DomainType `INSTRUMENT`, MessageType `ASTM_QUERY` / `ASTM_RESULT` / `ASTM_QC`, TransportChannel `ASTM`, MessageControlID = AMQP messageId, RawPayload, ProcessingStatus) and `INTF_OutboundMessageStaging` (`orders` domain, `ASTM_ORDER`, specimenBarcode, deliveryStatus). Use the same stored procedures or inserts that `OrderIngestionService` (line 195) uses.
- Create: `astm/order/AstmOrderPublisher.java`. It uses `RabbitTemplate` with correlated confirms and `mandatory`, the same rule as astm-server: a nack, a return or a 10 s timeout is an exception.
- Modify: `application-*.yml`: `spring.rabbitmq.publisher-confirm-type: correlated` and `publisher-returns: true`.
- Test: `AstmOrderPublisherTest`, with the same three cases as astm-server's `MessagingRoutingTest`: ack, nack and unroutable.

**Interfaces:**
- Produces: `boolean isDuplicate(String messageControlId)`; `long stageInbound(AstmContext ctx, String type, String messageId, String body, String status)`; `void markInbound(long id, String status, String error)`; `void publishOrder(AstmContext ctx, AstmMessageDto order)`.

- [ ] **Step 1:** Write the tests. Run; expect FAIL.
- [ ] **Step 2:** Implement. Run; expect PASS. Commit.

---

## Phase 4 — Core LIS: query → translated order

### Task C3: Barcode lookup stored procedure (needs N1, N3, N5)

**Files:**
- Create: `src/main/resources/db/astm/01_usp_ASTM_GetSpecimenOrderForInstrument.sql`
- Create: `astm/query/AstmOrderLookupRepository.java`, which calls it with `SimpleJdbcCall` on `locationJdbcTemplate`.

**Interfaces:**
- Stored procedure `usp_ASTM_GetSpecimenOrderForInstrument(@TenantId, @LocationId, @InstrumentId, @SpecimenBarcode)` returns two result sets:
  1. Patient and specimen: MRN, LastName, FirstName, DOB, Sex, Ward/Location, AccessionNumber, SpecimenId, SpecimenStatus.
  2. Lines: OrderedTestID, OrderedTestCode, IsPanelTest, ComponentTestCatalogID, ComponentTestCode, InstrumentTestCode (NULL when unmapped), OrderedTestStatus.
- The stored procedure path is `LIS_Specimens.SpecimenBarcode` → `LIS_SpecimenTestLink` → `LIS_OrderedTests` → `LIS_OrderedTestComponents` (`IsRedundant = 0`) → translation table (N1) for `@InstrumentId`, effective and not retired. It filters to queryable statuses (N5), excludes cancelled, resulted and verified tests, and joins the patient through `LIS_LabOrders.LISPatientID`.
- Java: `SpecimenOrder findForInstrument(AstmContext ctx, String barcode)`, returning `null` for an unknown barcode.

- [ ] **Step 1:** Write the stored procedure. You run it on the dev shard (N7). Verify it with one real barcode and attach the result to the PR.
- [ ] **Step 2:** Write `AstmOrderLookupRepositoryTest` with a mocked `SimpleJdbcCall`, testing the mapping of the two result sets. Run; expect FAIL. Implement, run; expect PASS. Commit.

### Task C4: Query consumer and translation

**Files:**
- Create: `astm/query/AstmQueryConsumer.java`, `@RabbitListener(queues = "lis.queries.instrument.inbound.q")` plus a DLQ listener on `lis.queries.instrument.inbound.dlq`.
- Create: `astm/query/AstmQueryService.java` and `astm/query/OrderTranslation.java`
- Test: `AstmQueryServiceTest`, `OrderTranslationTest`

**Interfaces:**
- `OrderTranslation.toOrderRecord(QueryRecordDto q, SpecimenOrder so) -> TranslatedOrder(OrderRecordDto record, List<String> unmappedComponents)`:
  - `universalTestId` is the distinct mapped `InstrumentTestCode`s in a stable order, joined with `\`.
  - `reportTypes` is `"Q"` when there are codes and `"Y"` when there are none.
  - `rackNumber`, `rackPosition` and `sampleNumberAttribute` are echoed from the query.
  - `specimenId` is the barcode, or `q.sampleId` when the barcode is unknown.
  - `actionCode` is `"N"`.
- `AstmQueryService.handle(AstmMessageDto query, String messageId)` resolves the context, skips duplicates, stages the query, translates each query record, publishes one order message per query, and stages the outbound order.
- The consumer acks only after the publish is confirmed. It rethrows otherwise, which leads to the DLQ after the delivery limit.

- [ ] **Step 1:** Write the tests in `OrderTranslationTest`:
  - `panelExpandsToMappedAnalyzerCodes`: a CBC panel whose components WBC, RBC and HGB are mapped gives `"WBC\\RBC\\HGB"` and `"Q"`.
  - `unmappedComponentIsReportedNotSent`
  - `otherInstrumentsCodesAreExcluded`
  - `noTestsGivesReportTypeY`
  - `unknownBarcodeStillReplies`
  - `rackAndAttributeAreEchoed`

  Run; expect FAIL.
- [ ] **Step 2:** Implement `OrderTranslation`. Run; expect PASS.
- [ ] **Step 3:** Write the tests in `AstmQueryServiceTest`:
  - `publishesOneOrderPerQueryWithInstrumentName`
  - `duplicateMessageIdIsIgnored`
  - `publishFailureRethrows`
  - `unknownInstrumentGoesToDlq`

  Implement. Run; expect PASS. Commit.
- [ ] **Step 4:** Measure the time from query to publish on dev. The target is under 2 s, well inside the IPU's query timeout. Record it in the PR.

---

## Phase 5 — Core LIS: results → result tables → verification

### Task C5: Result save stored procedures (needs N1, N2, N6)

**Files:**
- Create: `src/main/resources/db/astm/02_usp_ASTM_SaveInstrumentResult.sql`, with parameters TenantId, LocationId, InstrumentId, SpecimenBarcode, InstrumentTestCode, Value, Units, RefRange, AbnormalFlag, ResultStatus, ActionCode, CompletedAt, SourceMessageId, and OUTP.
  - It maps the code to ComponentTestCatalogID through the reverse translation, then to the OrderedTestID through `LIS_SpecimenTestLink` and `LIS_OrderedTestComponents`.
  - It inserts the result as a new version and never overwrites a verified one.
  - It sets the ordered test to RESULTED, and moves the order to AWAITING_VERIFICATION when every line has a result.
  - Its `outp` is SUCCESS, UNMAPPED_CODE, UNKNOWN_SPECIMEN or ALREADY_VERIFIED.
- Create: `03_usp_ASTM_SaveQcResult.sql` (N6), or nothing if QC is audit-only for now.
- Create: `astm/result/AstmResultRepository.java`

### Task C6: Results consumer

**Files:**
- Create: `astm/result/AstmResultConsumer.java`, `@RabbitListener(queues = "lis.results.instrument.inbound.q")` plus a DLQ listener. It dispatches on header `source` or the routing key: `source = ASTM` goes to `AstmResultService`; anything else (HL7 from Mirth) is staged as `PENDING_HANDLER` and acked.
- Create: `astm/result/AstmResultService.java`
- Test: `AstmResultConsumerTest`, `AstmResultServiceTest`

**Interfaces:**
- `AstmResultService.handle(AstmMessageDto msg, String messageId, String routingKey)` handles each type:
  - `RESULT` / `RETRY_RESULT`: calls the C5 stored procedure once per `resultRecord`, using the barcode from `orderRecords[0].specimenId`.
  - `QC_RESULT`: QC path only.
  - `ORDER_STATUS` (if A4): updates `INTF_OutboundMessageStaging.deliveryStatus`.
  - Unknown type: staged as `WARNING`.
- If any line returns UNMAPPED_CODE or UNKNOWN_SPECIMEN, the staging row is `PARTIAL`, with each failed line listed.

- [ ] **Step 1:** Write the tests:
  - `resultLinesAreSavedPerAnalyte`
  - `retryPrefixIsTreatedAsResult`
  - `duplicateMessageIdIsIgnored` (Review Focus 3)
  - `rerunIsStoredAsNewVersion` (Review Focus 4)
  - `qcNeverCallsPatientSave`
  - `hl7MessageIsStagedAndAcked` (Review Focus 5)
  - `unmappedCodeMarksPartialNotDlq`

  Run; expect FAIL.
- [ ] **Step 2:** Implement. Run; expect PASS. Commit.

### Task C7: Verification API

**Files:**
- Create: `astm/api/AstmResultController.java`, `GET /shard/astm/results?specimenBarcode=` (or `accessionNumber`). It returns the result lines with instrument, value, flags, version and status. The UI's verify screen calls it from the existing `AWAITING_VERIFICATION` queue.
- Create: `GET /shard/astm/messages?specimenBarcode=`, the trace from staging (query, order and results), for support staff.
- Test: `AstmResultControllerTest` (MockMvc, tenant and location params).

The verify action itself uses the existing department-verify flow (`usp_LIS_OpenDepartmentVerify`) and then the `ResultVerifiedRules.onResultVerified` hook. Changes to the UI screens themselves are a separate UI task; this plan delivers the API.

---

## Phase 6 — End to end on dev

### Task E1: E2E run and docs

- [ ] **Step 1:** In the Core LIS UI, create an order with a CBC panel for a test patient. Mint the tube, receive it, and confirm its status is IN_LAB.
- [ ] **Step 2:** Run astm-server (local profile, `ASTM_DB_*` set), Core LIS (dev), and the simulator with `sysmex-xn-e2e.json` using that barcode.
- [ ] **Step 3:** Check each stage:

  | Stage | Expected |
  |---|---|
  | `AnalyzerInboundMessages` | the QUERY row is PUBLISHED |
  | Core LIS staging | `ASTM_QUERY` processed |
  | `INTF_OutboundMessageStaging` | the order row |
  | `AnalyzerOutboundOrders` | SUCCESS, with RawMessage `O|…^^^^WBC\^^^^RBC…` |
  | Simulator | prints the order |
  | Results | RESULT row PUBLISHED; Core LIS result rows created; ordered test RESULTED; order in AWAITING_VERIFICATION; `GET /shard/astm/results` shows the values |
  | Verify in the UI | status VERIFIED |

- [ ] **Step 4:** Repeat with the negative cases: unknown barcode (`reportTypes = Y`), unmapped component, QC sample `QC-…`, and a duplicate redelivery (requeue a message by hand).
- [ ] **Step 5:** Update `docs/architecture.html`: a new section "Core LIS responsibilities", the flow SVGs, and the open items. Update the Core LIS docs (a new `docs/astm-integration.md` in that repo). Commit in both repos. Open a PR in each.

---

## Order of work and who does what

| Order | Work | Who | Blocked by |
|---|---|---|---|
| 1 | You answer N1–N8 | you | — |
| 2 | T1, A1, A2, A3 (A4 if yes) | me | N8 for running T1 |
| 3 | C1, C2 | me | N4 |
| 4 | C3 stored procedure → you run it → C4 | me + you | N1, N3, N5, N7 |
| 5 | C5 stored procedures → you run them → C6, C7 | me + you | N2, N6 |
| 6 | E1 | together | everything above |

Items 2 and 3 can start as soon as N4 and N8 are answered; the stored procedure work waits for the DDLs.

---

## Progress and decisions, 2026-11-30

Answers to N1-N8 and what was found in the dev shard (`infinity-lis-shard-1`, read-only login):

- **N1 translation:** `MST_INF_DestinationTestMapping` (`OrderedCode` for orders, `ReportedCode` for results). The Sysmex rows are per instrument group (`InstrumentGroupId = 4`, 31 codes), not per instrument: a row with `InstrumentId` wins over a group row.
- **N2 results:** no result table existed (`vw_RBS_VerifiedResult` is a placeholder). Designed `LIS_TestResults` (versioned, `IsCurrent`).
- **N3/N5:** tube must be `RECEIVED` or `IN_LAB`. Line status `RESULTED` (rank 70) already puts a line in the Awaiting verification queue (`ufn_LIS_OrderWorkLines`).
- **N4:** tenant 1, location 4; instruments `CXN21` (id 9) and `CXN22` (id 10), group 4 `CAHEM`, workstations 18/43/44.
- **N6 QC:** audit copy only (`INTF_InstrumentMessageLog`, status `QC_STORED`) until a QC engine exists.
- **Staging:** `INTF_InboundMessageStaging.ExternalSystemID` is NOT NULL and analyzers are not external systems, so C2 uses the new `INTF_InstrumentMessageLog` (unique `MessageControlID + Direction` is the duplicate guard).
- **Routing:** a line counts for an analyzer when its workstation routes to the instrument or its group (`MST_INF_WorkstationDestinationMapping`).

Done (uncommitted in both repos):

- [x] T1 topology script: query lane, `-SkipUsers` switch (both copies identical). Not run: needs the broker admin login.
- [x] A1, A2, A3 in astm-server; `mvn -B verify` passes.
- [x] C3, C5 SQL: `infinity-lis-services/src/main/resources/db/astm/01..03`. Not run (read-only login); parse-checked, read paths run read-only.
- [ ] A4 (order status back to Core LIS): waiting for yes/no.
- [ ] C1, C2, C4, C6, C7 (Java package `ai.imperium.infinitylis.astm`), A5, E1.

Open before the Java work: which `MST_INF_Instruments` row is astm-server's `SysmexXN` (CXN21 or CXN22); Core LIS dev/local profiles use `infinity-lis-shard-1-test`, so the scripts must be run there (and the mapping rows must exist there).

## Progress, 2026-11-30 (second session)

Answers: `SysmexXN` is `CXN21`; A4 yes; the end-to-end run gets its own Core LIS profile (the `-test` databases stay for UI testing). You ran the topology script on dev, `astm-schema.sql` on `infinity-lis-astm-dev` and scripts 01 to 03 on `infinity-lis-shard-1`.

- [x] T1, A1, A2, A3, C3, C5 committed (astm `2581eae`, Core LIS `b79467f`).
- [x] A4: `ORDER_STATUS` on `results.instrument.astm.status` (`OrderStatusPublisher`); the order is stored under the AMQP `message-id` of the Core LIS and a duplicate delivery is ignored.
- [x] C1, C2, C4, C6, C7: package `ai.imperium.infinitylis.astm`, 33 unit tests.
- [x] A5: `instrument-simulator/src/main/resources/sysmex-xn-e2e.json`, runbook section 6.2.
- [ ] E1: the end-to-end run itself. Needs a received CBC tube and a Core LIS profile pointing at the shard that has the scripts.

Changes from the plan as written:

- JSON is read with `JsonNode` and the order is built as an `ObjectNode`; there are no DTO copies of the astm-model classes.
- `INTF_InstrumentMessageLog` replaces staging for ASTM messages. Only the HL7 pass-through on the shared results queue uses `INTF_InboundMessageStaging` (`PENDING_HANDLER`).
- No listeners on the dead-letter queues: a dead letter stays in its `.dlq`, and the log row is already `ERROR` with the reason.
- Results are filed in one procedure call per message (JSON array), not one call per result.
- The listeners are behind `lis.astm.enabled` (true in local and dev, false in stage and prod until the query queue exists there).
