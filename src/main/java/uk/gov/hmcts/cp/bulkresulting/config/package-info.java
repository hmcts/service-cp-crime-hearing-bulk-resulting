/**
 * The service's Spring configuration: typed settings records ({@code BulkResultingProperties},
 * {@code InflightProperties}, {@code PipelineProperties}, {@code OutcomeEventsProperties},
 * {@code ReconcileProperties}), each slice's bean wiring ({@code ServiceConfiguration},
 * {@code SubmitConfiguration}, {@code PipelineConfiguration}, {@code OutcomeEventsConfiguration},
 * {@code ReconcileConfiguration}) and the auto-configurations holding each slice's default hook beans,
 * which a replacement bean always wins over ({@code SubmitDefaultsAutoConfiguration},
 * {@code PipelineDefaultsAutoConfiguration}, {@code OutcomeEventsDefaultsAutoConfiguration},
 * {@code ReconcileDefaultsAutoConfiguration}).
 *
 * <p>Start-up refuses an unsafe combination of settings, naming the setting: 004's dispatch {@code on}
 * without 006's expired-wait pair, for one; {@code ReconcileSettingsValidator} maps reconcile's bound
 * settings to the core's {@code ReconcileSettingsRules}. {@code ReconcileConfiguration} binds 006's
 * {@code ReconcileExpiredWaitRule} and its store as 004's {@code UnconfirmedMove} unconditionally, so
 * 004's default pair steps aside together; no setting turns reconcile off.</p>
 *
 * <p>This package wires the others and holds no rule of its own; no core depends on it.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.config;
