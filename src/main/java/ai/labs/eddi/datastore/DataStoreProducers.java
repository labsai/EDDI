/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.changes.IConfigChangeStore;
import ai.labs.eddi.configs.changes.mongo.ConfigChangeStore;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.MongoConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.PostgresConnectionNameClaimStore;
import ai.labs.eddi.configs.deployment.IDeploymentStorage;
import ai.labs.eddi.configs.deployment.mongo.MongoDeploymentStorage;
import ai.labs.eddi.configs.migration.IMigrationLogStore;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.MigrationLogStore;
import ai.labs.eddi.configs.migration.MigrationManager;
import ai.labs.eddi.configs.branding.IBrandingStore;
import ai.labs.eddi.configs.branding.mongo.BrandingStore;
import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.mongo.GlobalVariableStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.mongo.MongoUserMemoryStore;
import ai.labs.eddi.datastore.mongo.GridFsAttachmentStore;
import ai.labs.eddi.datastore.mongo.GridFsBlobBackend;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresAuditCheckpointPublicationStore;
import ai.labs.eddi.datastore.postgres.PostgresAuditCheckpointStore;
import ai.labs.eddi.datastore.postgres.PostgresAuditStore;
import ai.labs.eddi.datastore.postgres.PostgresBrandingStore;
import ai.labs.eddi.datastore.postgres.PostgresAttachmentStore;
import ai.labs.eddi.datastore.postgres.PgChunksBlobBackend;
import ai.labs.eddi.datastore.postgres.PostgresConversationCheckpointStore;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresDatabaseLogs;
import ai.labs.eddi.datastore.postgres.PostgresDeploymentStorage;
import ai.labs.eddi.datastore.postgres.PostgresGlobalVariableStore;
import ai.labs.eddi.datastore.postgres.PostgresAlertEventStore;
import ai.labs.eddi.datastore.postgres.PostgresConfigChangeStore;
import ai.labs.eddi.datastore.postgres.PostgresErasureTombstoneStore;
import ai.labs.eddi.datastore.postgres.PostgresAlertRuleStore;
import ai.labs.eddi.datastore.postgres.PostgresConversationRatingStore;
import ai.labs.eddi.datastore.postgres.PostgresHitlToolJournalStore;
import ai.labs.eddi.datastore.postgres.PostgresMigrationLogStore;
import ai.labs.eddi.datastore.postgres.PostgresMigrationManager;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresScheduleStore;
import ai.labs.eddi.datastore.postgres.PostgresUserConversationStore;
import ai.labs.eddi.datastore.postgres.PostgresUserMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresAgentTriggerStore;
import ai.labs.eddi.engine.audit.AuditStore;
import ai.labs.eddi.datastore.mongo.MongoDocumentJobStore;
import ai.labs.eddi.datastore.postgres.PostgresDocumentJobStore;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.configs.rag.approvals.IKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.MongoKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.rag.approvals.PostgresKnowledgeBaseApprovalStore;
import ai.labs.eddi.engine.documents.library.team.ITeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.MongoTeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.library.team.PostgresTeamLibrarySettingsStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.MongoDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.PostgresDocumentSpendStore;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.MongoDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.PostgresDelegationAllowanceStore;
import ai.labs.eddi.engine.pricing.ISpendOutboxStore;
import ai.labs.eddi.engine.pricing.MongoSpendOutboxStore;
import ai.labs.eddi.engine.pricing.PostgresSpendOutboxStore;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointPublicationStore;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.MongoAuditCheckpointPublicationStore;
import ai.labs.eddi.engine.audit.checkpoint.MongoAuditCheckpointStore;
import ai.labs.eddi.engine.health.IHealthAlertStateStore;
import ai.labs.eddi.engine.health.IHealthDailyStore;
import ai.labs.eddi.engine.health.IHealthDirtyDayStore;
import ai.labs.eddi.engine.health.IHealthMarkerStore;
import ai.labs.eddi.engine.health.IHealthEventStore;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.IHealthProfileStore;
import ai.labs.eddi.engine.health.IHealthReportLinkStore;
import ai.labs.eddi.engine.health.IHealthTurnStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthAlertStateStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthDailyStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthDirtyDayStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthMarkerStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthEventStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthOutcomeStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthProfileStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthReportLinkStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthTurnStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthAlertStateStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthDailyStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthDirtyDayStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthMarkerStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthEventStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthOutcomeStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthProfileStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthReportLinkStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthTurnStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.mongo.HitlToolJournalStore;
import ai.labs.eddi.engine.alerts.IAlertEventStore;
import ai.labs.eddi.engine.alerts.IAlertRuleStore;
import ai.labs.eddi.engine.alerts.mongo.AlertEventStore;
import ai.labs.eddi.engine.gdpr.erasure.IErasureTombstoneStore;
import ai.labs.eddi.engine.gdpr.erasure.mongo.ErasureTombstoneStore;
import ai.labs.eddi.engine.alerts.mongo.AlertRuleStore;
import ai.labs.eddi.datastore.postgres.PostgresApprovalDecisionStore;
import ai.labs.eddi.datastore.postgres.PostgresErasedSubjectStore;
import ai.labs.eddi.datastore.postgres.PostgresAuditSampleStore;
import ai.labs.eddi.datastore.postgres.PostgresLessonHistoryStore;
import ai.labs.eddi.datastore.postgres.PostgresOutcomeEventStore;
import ai.labs.eddi.engine.groups.lessons.ILessonHistoryStore;
import ai.labs.eddi.engine.groups.lessons.mongo.MongoLessonHistoryStore;
import ai.labs.eddi.engine.groups.outcomes.IOutcomeEventStore;
import ai.labs.eddi.engine.groups.outcomes.mongo.MongoOutcomeEventStore;
import ai.labs.eddi.datastore.postgres.PostgresAutonomyStateStore;
import ai.labs.eddi.engine.gdpr.IErasedSubjectStore;
import ai.labs.eddi.engine.gdpr.mongo.MongoErasedSubjectStore;
import ai.labs.eddi.engine.hitl.oversight.analytics.IApprovalDecisionStore;
import ai.labs.eddi.engine.hitl.oversight.analytics.mongo.MongoApprovalDecisionStore;
import ai.labs.eddi.engine.hitl.oversight.autonomy.IAutonomyStateStore;
import ai.labs.eddi.engine.hitl.oversight.autonomy.mongo.MongoAutonomyStateStore;
import ai.labs.eddi.engine.hitl.oversight.samples.IAuditSampleStore;
import ai.labs.eddi.engine.hitl.oversight.samples.mongo.MongoAuditSampleStore;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.mongo.ConversationRatingStore;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.attachments.IAttachmentGrantMigration;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.blob.BlobBackend;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.memory.IConversationCheckpointStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MongoConversationCheckpointStore;
import ai.labs.eddi.engine.runtime.DatabaseLogs;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestedFileStore;
import ai.labs.eddi.datastore.postgres.PostgresIngestedFileStore;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionStateStore;
import ai.labs.eddi.datastore.postgres.PostgresIngestionStateStore;
import ai.labs.eddi.datastore.postgres.PostgresProviderCooldownStore;
import ai.labs.eddi.datastore.postgres.PostgresIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionBudgetStore;
import ai.labs.eddi.modules.llm.impl.IProviderCooldownStore;
import ai.labs.eddi.modules.llm.mongo.MongoProviderCooldownStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.mongo.MongoScheduleStore;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.MongoTenantQuotaStore;
import ai.labs.eddi.engine.tenancy.PostgresTenantQuotaStore;
import ai.labs.eddi.engine.pricing.IModelPriceCatalogStore;
import ai.labs.eddi.engine.pricing.mongo.MongoModelPriceCatalogStore;
import ai.labs.eddi.datastore.postgres.PostgresModelPriceCatalogStore;
import ai.labs.eddi.datastore.postgres.PostgresSpendControlChangeStore;
import ai.labs.eddi.engine.spendcontrol.ISpendControlChangeStore;
import ai.labs.eddi.engine.spendcontrol.mongo.MongoSpendControlChangeStore;
import ai.labs.eddi.engine.groups.budget.ITeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.MongoTeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.PostgresTeamBudgetStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.IPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.MongoPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PostgresPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.tools.quota.IToolQuotaStore;
import ai.labs.eddi.modules.llm.tools.quota.MongoToolQuotaStore;
import ai.labs.eddi.modules.llm.tools.quota.PostgresToolQuotaStore;
import ai.labs.eddi.engine.triggermanagement.IAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.mongo.AgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.mongo.UserConversationStore;
import ai.labs.eddi.integrations.email.ledger.IEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.MongoEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.MongoEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.MongoEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.PostgresEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.PostgresEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.PostgresEmailMessageLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.MongoWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.MongoWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.PostgresWatchItemLedger;
import ai.labs.eddi.integrations.watch.ledger.PostgresWatchStateStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.MongoSlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.PostgresSlackApprovalRecordStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.MongoTeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.PostgresTeamsConversationReferenceStore;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.oauth.IOAuthStateStore;
import ai.labs.eddi.connections.oauth.MongoOAuthStateStore;
import ai.labs.eddi.connections.oauth.PostgresOAuthStateStore;
import ai.labs.eddi.connections.grants.MongoConnectionGrantStore;
import ai.labs.eddi.connections.grants.PostgresConnectionGrantStore;
import ai.labs.eddi.connections.settings.IConnectionSettingsStore;
import ai.labs.eddi.connections.settings.MongoConnectionSettingsStore;
import ai.labs.eddi.connections.settings.PostgresConnectionSettingsStore;
import ai.labs.eddi.engine.security.spaces.directory.IUserDirectoryStore;
import ai.labs.eddi.engine.security.spaces.directory.MongoUserDirectoryStore;
import ai.labs.eddi.engine.security.spaces.directory.PostgresUserDirectoryStore;
import ai.labs.eddi.engine.security.spaces.notifications.IWorkspaceNotificationStore;
import ai.labs.eddi.engine.security.spaces.notifications.MongoWorkspaceNotificationStore;
import ai.labs.eddi.engine.security.spaces.notifications.PostgresWorkspaceNotificationStore;
import ai.labs.eddi.engine.security.spaces.settings.IWorkspaceSettingsStore;
import ai.labs.eddi.engine.security.spaces.settings.MongoWorkspaceSettingsStore;
import ai.labs.eddi.engine.security.spaces.settings.PostgresWorkspaceSettingsStore;
import ai.labs.eddi.engine.org.IOrgMarkerStore;
import ai.labs.eddi.engine.org.MongoOrgMarkerStore;
import ai.labs.eddi.engine.org.PostgresOrgMarkerStore;
import ai.labs.eddi.engine.updatecheck.ISystemSettingStore;
import ai.labs.eddi.engine.updatecheck.MongoSystemSettingStore;
import ai.labs.eddi.engine.updatecheck.PostgresSystemSettingStore;
import ai.labs.eddi.secrets.persistence.ISecretPersistence;
import ai.labs.eddi.secrets.persistence.MongoSecretPersistence;
import ai.labs.eddi.secrets.persistence.PostgresSecretPersistence;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Map;
import java.util.function.Supplier;

/**
 * CDI producer that selects the correct datastore implementation at
 * <b>runtime</b> based on the {@code eddi.datastore.type} configuration
 * property.
 * <p>
 * Both MongoDB and PostgreSQL store implementations are compiled into the same
 * JAR. All stores are annotated {@code @DefaultBean}, so these non-default
 * {@code @Produces} methods take priority. Each method uses {@link Instance}
 * for lazy resolution — only the selected store is ever instantiated.
 * <p>
 * <b>Design rationale:</b> {@code @IfBuildProfile} is build-time only (requires
 * separate JARs per database). This producer enables a single Docker image that
 * supports both MongoDB and PostgreSQL, controlled by the
 * {@code EDDI_DATASTORE_TYPE} environment variable.
 *
 * @since 6.0.0
 */
@ApplicationScoped
public class DataStoreProducers {

    @ConfigProperty(name = "eddi.datastore.type", defaultValue = "mongodb")
    String datastoreType;

    private boolean isPostgres() {
        return DatastoreType.isPostgres(datastoreType);
    }

    @Produces
    @ApplicationScoped
    public IScheduleStore scheduleStore(Instance<MongoScheduleStore> mongo, Instance<PostgresScheduleStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IIngestionStateStore ingestionStateStore(Instance<MongoIngestionStateStore> mongo,
                                                    Instance<PostgresIngestionStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IProviderCooldownStore providerCooldownStore(Instance<MongoProviderCooldownStore> mongo,
                                                        Instance<PostgresProviderCooldownStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IIngestionBudgetStore ingestionBudgetStore(Instance<MongoIngestionBudgetStore> mongo,
                                                      Instance<PostgresIngestionBudgetStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IIngestedFileStore ingestedFileStore(Instance<MongoIngestedFileStore> mongo,
                                                Instance<PostgresIngestedFileStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHitlToolJournalStore hitlToolJournalStore(Instance<HitlToolJournalStore> mongo,
                                                      Instance<PostgresHitlToolJournalStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConversationRatingStore conversationRatingStore(Instance<ConversationRatingStore> mongo,
                                                            Instance<PostgresConversationRatingStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IApprovalDecisionStore approvalDecisionStore(Instance<MongoApprovalDecisionStore> mongo,
                                                        Instance<PostgresApprovalDecisionStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IErasedSubjectStore erasedSubjectStore(Instance<MongoErasedSubjectStore> mongo, Instance<PostgresErasedSubjectStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ILessonHistoryStore lessonHistoryStore(Instance<MongoLessonHistoryStore> mongo, Instance<PostgresLessonHistoryStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IOutcomeEventStore outcomeEventStore(Instance<MongoOutcomeEventStore> mongo, Instance<PostgresOutcomeEventStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAuditSampleStore auditSampleStore(Instance<MongoAuditSampleStore> mongo, Instance<PostgresAuditSampleStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAutonomyStateStore autonomyStateStore(Instance<MongoAutonomyStateStore> mongo, Instance<PostgresAutonomyStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAlertRuleStore alertRuleStore(Instance<AlertRuleStore> mongo, Instance<PostgresAlertRuleStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAlertEventStore alertEventStore(Instance<AlertEventStore> mongo, Instance<PostgresAlertEventStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConfigChangeStore configChangeStore(Instance<ConfigChangeStore> mongo, Instance<PostgresConfigChangeStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IErasureTombstoneStore erasureTombstoneStore(Instance<ErasureTombstoneStore> mongo, Instance<PostgresErasureTombstoneStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConversationMemoryStore conversationMemoryStore(Instance<ConversationMemoryStore> mongo,
                                                            Instance<PostgresConversationMemoryStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IDatabaseLogs databaseLogs(Instance<DatabaseLogs> mongo, Instance<PostgresDatabaseLogs> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IUserMemoryStore userMemoryStore(Instance<MongoUserMemoryStore> mongo, Instance<PostgresUserMemoryStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IResourceStorageFactory resourceStorageFactory(Instance<MongoResourceStorageFactory> mongo,
                                                          Instance<PostgresResourceStorageFactory> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAuditStore auditStore(Instance<AuditStore> mongo, Instance<PostgresAuditStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAuditCheckpointStore auditCheckpointStore(Instance<MongoAuditCheckpointStore> mongo, Instance<PostgresAuditCheckpointStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAuditCheckpointPublicationStore auditCheckpointPublicationStore(Instance<MongoAuditCheckpointPublicationStore> mongo,
                                                                            Instance<PostgresAuditCheckpointPublicationStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ISecretPersistence secretPersistence(Instance<MongoSecretPersistence> mongo, Instance<PostgresSecretPersistence> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConnectionGrantStore connectionGrantStore(Instance<MongoConnectionGrantStore> mongo,
                                                      Instance<PostgresConnectionGrantStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConnectionNameClaimStore connectionNameClaimStore(Instance<MongoConnectionNameClaimStore> mongo,
                                                              Instance<PostgresConnectionNameClaimStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ISlackApprovalRecordStore slackApprovalRecordStore(Instance<MongoSlackApprovalRecordStore> mongo,
                                                              Instance<PostgresSlackApprovalRecordStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ITeamsConversationReferenceStore teamsConversationReferenceStore(Instance<MongoTeamsConversationReferenceStore> mongo,
                                                                            Instance<PostgresTeamsConversationReferenceStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IToolQuotaStore toolQuotaStore(Instance<MongoToolQuotaStore> mongo, Instance<PostgresToolQuotaStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IPendingSubAgentDeleteStore pendingSubAgentDeleteStore(Instance<MongoPendingSubAgentDeleteStore> mongo,
                                                                  Instance<PostgresPendingSubAgentDeleteStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IDocumentSpendStore documentSpendStore(Instance<MongoDocumentSpendStore> mongo, Instance<PostgresDocumentSpendStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IDelegationAllowanceStore delegationAllowanceStore(Instance<MongoDelegationAllowanceStore> mongo,
                                                              Instance<PostgresDelegationAllowanceStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ISpendOutboxStore spendOutboxStore(Instance<MongoSpendOutboxStore> mongo, Instance<PostgresSpendOutboxStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IDocumentJobStore documentJobStore(Instance<MongoDocumentJobStore> mongo, Instance<PostgresDocumentJobStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ITeamBudgetStore teamBudgetStore(Instance<MongoTeamBudgetStore> mongo, Instance<PostgresTeamBudgetStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IOAuthStateStore oauthStateStore(Instance<MongoOAuthStateStore> mongo, Instance<PostgresOAuthStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConnectionSettingsStore connectionSettingsStore(Instance<MongoConnectionSettingsStore> mongo,
                                                            Instance<PostgresConnectionSettingsStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IUserConversationStore userConversationStore(Instance<UserConversationStore> mongo, Instance<PostgresUserConversationStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAgentTriggerStore agentTriggerStore(Instance<AgentTriggerStore> mongo, Instance<PostgresAgentTriggerStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IDeploymentStorage deploymentStorage(Instance<MongoDeploymentStorage> mongo, Instance<PostgresDeploymentStorage> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IMigrationLogStore migrationLogStore(Instance<MigrationLogStore> mongo, Instance<PostgresMigrationLogStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IMigrationManager migrationManager(Instance<MigrationManager> mongo, Instance<PostgresMigrationManager> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IGlobalVariableStore globalVariableStore(Instance<GlobalVariableStore> mongo, Instance<PostgresGlobalVariableStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IBrandingStore brandingStore(Instance<BrandingStore> mongo, Instance<PostgresBrandingStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IConversationCheckpointStore conversationCheckpointStore(
                                                                    Instance<MongoConversationCheckpointStore> mongo,
                                                                    Instance<PostgresConversationCheckpointStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IAttachmentStore attachmentStore(
                                            Instance<GridFsAttachmentStore> mongo,
                                            Instance<PostgresAttachmentStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    /**
     * The blob backend large attachments are written to, and read back by locator.
     * Only this database's backend is listed, and it is created on first use, so
     * the other database's bean is never touched. An impossible
     * {@code eddi.attachments.blob.backend} throws here, which
     * {@code BlobBackendStartupCheck} turns into a failed startup.
     */
    @Produces
    @Singleton
    public BlobBackendSelector blobBackendSelector(
                                                   @ConfigProperty(name = "eddi.attachments.blob.backend",
                                                                   defaultValue = BlobBackendSelector.AUTO) String configured,
                                                   Instance<GridFsBlobBackend> gridFs,
                                                   Instance<PgChunksBlobBackend> pgChunks) {
        String writeBackend = BlobBackendSelector.resolve(configured, datastoreType);
        Map<String, Supplier<BlobBackend>> available = isPostgres()
                ? Map.of(BlobBackendSelector.PG_CHUNKS, pgChunks::get)
                : Map.of(BlobBackendSelector.GRIDFS, gridFs::get);
        return new BlobBackendSelector(writeBackend, available);
    }

    /** The active attachment store, as the grant backfill sees it. */
    @Produces
    @ApplicationScoped
    public IAttachmentGrantMigration attachmentGrantMigration(
                                                              Instance<GridFsAttachmentStore> mongo,
                                                              Instance<PostgresAttachmentStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ITenantQuotaStore tenantQuotaStore(
                                              Instance<MongoTenantQuotaStore> mongo,
                                              Instance<PostgresTenantQuotaStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IModelPriceCatalogStore modelPriceCatalogStore(Instance<MongoModelPriceCatalogStore> mongo,
                                                          Instance<PostgresModelPriceCatalogStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ISpendControlChangeStore spendControlChangeStore(Instance<MongoSpendControlChangeStore> mongo,
                                                            Instance<PostgresSpendControlChangeStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IUserDirectoryStore userDirectoryStore(Instance<MongoUserDirectoryStore> mongo, Instance<PostgresUserDirectoryStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IWorkspaceNotificationStore workspaceNotificationStore(Instance<MongoWorkspaceNotificationStore> mongo,
                                                                  Instance<PostgresWorkspaceNotificationStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IWorkspaceSettingsStore workspaceSettingsStore(Instance<MongoWorkspaceSettingsStore> mongo,
                                                          Instance<PostgresWorkspaceSettingsStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ITeamLibrarySettingsStore teamLibrarySettingsStore(Instance<MongoTeamLibrarySettingsStore> mongo,
                                                              Instance<PostgresTeamLibrarySettingsStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IKnowledgeBaseApprovalStore knowledgeBaseApprovalStore(Instance<MongoKnowledgeBaseApprovalStore> mongo,
                                                                  Instance<PostgresKnowledgeBaseApprovalStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IOrgMarkerStore orgMarkerStore(Instance<MongoOrgMarkerStore> mongo, Instance<PostgresOrgMarkerStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public ISystemSettingStore systemSettingStore(Instance<MongoSystemSettingStore> mongo, Instance<PostgresSystemSettingStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IEmailMessageLedger emailMessageLedger(Instance<MongoEmailMessageLedger> mongo, Instance<PostgresEmailMessageLedger> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IEmailMailboxStateStore emailMailboxStateStore(Instance<MongoEmailMailboxStateStore> mongo,
                                                          Instance<PostgresEmailMailboxStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IEmailSuppressionStore emailSuppressionStore(Instance<MongoEmailSuppressionStore> mongo,
                                                        Instance<PostgresEmailSuppressionStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IWatchStateStore watchStateStore(Instance<MongoWatchStateStore> mongo, Instance<PostgresWatchStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IWatchItemLedger watchItemLedger(Instance<MongoWatchItemLedger> mongo, Instance<PostgresWatchItemLedger> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthTurnStore healthTurnStore(Instance<MongoHealthTurnStore> mongo, Instance<PostgresHealthTurnStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthDailyStore healthDailyStore(Instance<MongoHealthDailyStore> mongo, Instance<PostgresHealthDailyStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthDirtyDayStore healthDirtyDayStore(Instance<MongoHealthDirtyDayStore> mongo, Instance<PostgresHealthDirtyDayStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthMarkerStore healthMarkerStore(Instance<MongoHealthMarkerStore> mongo, Instance<PostgresHealthMarkerStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthOutcomeStore healthOutcomeStore(Instance<MongoHealthOutcomeStore> mongo, Instance<PostgresHealthOutcomeStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthEventStore healthEventStore(Instance<MongoHealthEventStore> mongo, Instance<PostgresHealthEventStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthProfileStore healthProfileStore(Instance<MongoHealthProfileStore> mongo, Instance<PostgresHealthProfileStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthAlertStateStore healthAlertStateStore(Instance<MongoHealthAlertStateStore> mongo,
                                                        Instance<PostgresHealthAlertStateStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }

    @Produces
    @ApplicationScoped
    public IHealthReportLinkStore healthReportLinkStore(Instance<MongoHealthReportLinkStore> mongo,
                                                        Instance<PostgresHealthReportLinkStore> postgres) {
        return isPostgres() ? postgres.get() : mongo.get();
    }
}
