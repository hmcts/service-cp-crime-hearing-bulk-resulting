/**
 * The service's Spring configuration: typed settings records ({@code BulkResultingProperties},
 * {@code InflightProperties}, {@code PipelineProperties}, {@code OutcomeEventsProperties},
 * {@code ReconcileProperties}), each slice's bean wiring ({@code ServiceConfiguration},
 * {@code SubmitConfiguration}, {@code PipelineConfiguration}, {@code OutcomeEventsConfiguration},
 * {@code ReconcileConfiguration}) and the auto-configurations holding each slice's default hook beans,
 * which a replacement bean always wins over ({@code SubmitDefaultsAutoConfiguration},
 * {@code PipelineDefaultsAutoConfiguration}, {@code OutcomeEventsDefaultsAutoConfiguration},
 * {@code ReconcileDefaultsAutoConfiguration}); and 005's applier worker pool ({@code ApplierWorkers}), a
 * {@code SmartLifecycle} that stops after the JMS listener and drains the applications under way.
 *
 * <p>Start-up refuses an unsafe combination of settings, naming the setting: 004's dispatch {@code on}
 * without both 006's expired-wait pair and 005's outcome source ({@code bulkresulting.events.enabled}),
 * for one; {@code ReconcileSettingsValidator} maps reconcile's bound settings to the core's
 * {@code ReconcileSettingsRules}. {@code ReconcileConfiguration} binds 006's
 * {@code ReconcileExpiredWaitRule} and its store as 004's {@code UnconfirmedMove} unconditionally, so
 * 004's default pair steps aside together; no setting turns reconcile off. {@code AuthorisationRequired}
 * stops start-up unless the authorisation filter is switched on ({@code authz.http.enabled=true}).</p>
 *
 * <p>This package wires the others; its only rules are these start-up refusals of unsafe settings, and no
 * core depends on it.</p>
 */
package uk.gov.hmcts.cp.bulkresulting.config;
