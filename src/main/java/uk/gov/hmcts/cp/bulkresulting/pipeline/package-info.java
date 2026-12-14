/**
 * The per-hearing pipeline's application core (004-hearing-pipeline), as far as this slice builds it:
 * User Story 2, attendance for every defendant before the share.
 *
 * <p>Built: the claim of a due row that 005 has recorded at DRAFT_SAVED (or at ATTENDANCE_SENT with
 * the last defendant confirmed), an in-flight slot taken in the claim, the step planner's attendance
 * order (FR-029, FR-038), the correlation id (FR-017), commit-before-send with a fenced
 * compare-and-set and a pre-send check (FR-005, FR-005a), the call-result table for a command
 * (FR-034, FR-034a), back-off and its budget (FR-035), the expired-wait ports with 004's WAIT-only
 * defaults (FR-033), final moves that release the slot and roll the batch up (FR-012, FR-014), and the
 * dispatch gate (FR-008a).</p>
 *
 * <p>Not built yet: the access re-check and the read step (User Story 3), the save and the share
 * (User Story 1), the template pass, the permission sweep, the write guard and the full transaction
 * bounds (User Story 5), and 007's hook ports. A row whose every defendant is confirmed waits for the
 * share step, one event wait at a time, holding its slot.</p>
 *
 * <p>Depends only on {@code pipeline.port} and {@code submit} (the attendance type); never on JDBC,
 * HTTP or Spring.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.pipeline;
