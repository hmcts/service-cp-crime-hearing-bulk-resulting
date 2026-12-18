/**
 * The per-hearing pipeline's application core (004-hearing-pipeline), as far as it is built: User
 * Story 3's read step, User Story 2, attendance for every defendant before the share, and User Story
 * 1's share.
 *
 * <p>Built: the read step ({@code ReadStep}: the access re-check first, through
 * {@code AccessRecheck}, unless passed, its pass recorded with the run's result (FR-018, FR-018a),
 * and the permission gone sweeping the batch's rows not yet past it ({@code PermissionSweep}, FR-018b); the hearing read as the submitter, a shared day judged
 * by {@code SharedDayRule} with {@code ResultLineIds}, the eligibility checks and the draft rule; the
 * row settled, backed off or left at READ with the version and ids read, nothing written to hearing);
 * the claim of a due row that 005 has recorded at DRAFT_SAVED (or at ATTENDANCE_SENT with
 * the last defendant confirmed), or a sent command's row past its deadline, an in-flight slot taken in the claim, the step planner's attendance
 * order (FR-029, FR-038), the correlation id (FR-017), commit-before-send with a fenced
 * compare-and-set and a pre-send check (FR-005, FR-005a), the call-result table for a command
 * (FR-034, FR-034a), back-off and its budget (FR-035), the expired-wait ports with 004's WAIT-only
 * defaults (FR-033), final moves that release the slot and roll the batch up (FR-012, FR-014), and the
 * dispatch gate (FR-008a); the send window ({@code SendWindow}, FR-005a), started on the monotonic
 * clock just before each command's (b) and checked by the command client's write guard; the template pass ({@code TemplatePass}, FR-026a), first in each poll:
 * each batch with due PENDING rows judged once by 003's {@code TemplateLinkCheck}, a broken batch's
 * rows moved to TECHNICAL_FAILURE (TEMPLATE_LINK) with no slot, only the batches judged intact
 * admitted to the claim and left out of the pass's list, and a stored template that cannot be read
 * kept to its batch (never admitted, never moved).</p>
 *
 * <p>Each claimed row carries its processing deadline on the database clock and on the monotonic
 * clock ({@code PipelineRow}), from which the row store bounds every transaction run under the claim.</p>
 *
 * <p>The worker tells 007's hook ({@code PipelineObserver}) of each run's end, an uncertain send, a
 * repeat once its (b) has committed, a lost write, a committed move to UNCONFIRMED and a wait ended
 * by its deadline; the hook's arguments carry identifiers, statuses and bounded codes only.</p>
 *
 * <p>The share ({@code ShareLineBuilder}, FR-023, FR-024, FR-031): once every defendant's attendance
 * is confirmed in the attempt, one copy of each template line per offence read, with this batch's line
 * ids, the hearing date as {@code orderedDate}, today in Europe/London as {@code sharedDate} and the
 * clerk profile as {@code delegatedPowers}, read from the batch through {@code Batches}; sent as the
 * submitter at the version read plus one, recorded as sent first with its id kept in the row's share
 * ids, and never sent again in its attempt once it may have reached hearing (FR-017a, FR-036). A share
 * recorded as sent and past its deadline goes to the expired-wait rule; a REPEAT waits again.</p>
 *
 * <p>Not built yet: the save (User Story 1, gated on FR-025), and 007's beans for the hook ports.</p>
 *
 * <p>Depends only on {@code pipeline.port}, {@code submit} (the attendance type, the template line),
 * {@code template} (the link check) and
 * {@code search.HearingDraft} (the draft answer, shared with the search); never on JDBC, HTTP or
 * Spring.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.pipeline;
