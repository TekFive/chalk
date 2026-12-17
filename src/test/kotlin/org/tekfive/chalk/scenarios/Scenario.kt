package org.tekfive.chalk.scenarios

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import org.tekfive.chalk.audit.AuditChain
import org.tekfive.chalk.audit.AuditPruner
import org.tekfive.chalk.audit.AuditRelay
import org.tekfive.chalk.audit.AuditVerifier
import org.tekfive.chalk.audit.DatabaseAuditStage
import org.tekfive.chalk.audit.change.ChangeAudit
import org.tekfive.chalk.audit.change.ChangeAuditSchema
import org.tekfive.chalk.audit.data.DataAudit
import org.tekfive.chalk.audit.data.DataAuditIndex
import org.tekfive.chalk.audit.data.DataAuditSchema
import org.tekfive.chalk.audit.data.Fingerprinter
import org.tekfive.chalk.audit.data.RecordPruner
import org.tekfive.chalk.audit.data.ReferenceCipher
import org.tekfive.chalk.audit.data.TrackingVerifier
import org.tekfive.chalk.audit.event.EventAudit
import org.tekfive.chalk.audit.event.EventAuditSchema
import org.tekfive.chalk.audit.event.EventHandling
import org.tekfive.chalk.audit.search.AuditSearch
import org.tekfive.chalk.audit.search.SubjectReferences
import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.CounterpartyRating
import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.SensitivityFilter
import org.tekfive.chalk.classification.SensitivityLevel
import org.tekfive.chalk.classification.SensitivityPolicy
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.pipeline.ClassificationPipeline
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.pipeline.PipelineSchema
import org.tekfive.chalk.classification.pipeline.PipelineStage
import org.tekfive.chalk.classification.pipeline.PipelineVersion
import org.tekfive.chalk.classification.pipeline.StageKind
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.chalk.resource.ResourceType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.tekfive.keep.db.DatabaseHandle
import org.tekfive.keep.encryption.KeysetTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One stage of a pipeline a scenario defines. No templates listed means every data type the stage can find. */
class StageSpec(
    val name: String,
    val kind: StageKind,
    val threshold: Double,
    val model: ClassificationModel?,
    val templates: List<DataTypeTemplate>,
)

/**
 * The base of every scenario: classification and the audit ledger wired together the way an application wires
 * them, on an empty database. A scenario calls the library directly. What is here only saves the setup, and every
 * value a scenario uses is made up.
 *
 * Data is handled at one level, `Restricted`, whose history is kept for 30 days, until a scenario adds a level
 * with [level].
 */
abstract class Scenario {
    private val userType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0001"), "User")
    protected val importType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0002"), "Import")
    protected val runType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0003"), "Workflow run")
    protected val systemType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0004"), "System")
    protected val patientKind = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0005"), "Patient")
    private val partnerType = ResourceType(UUID.fromString("0f2f6f0e-6a55-4c0f-9d39-2f5e3c1b0006"), "Partner")
    protected val admin = userType.ref("synthetic-admin")
    protected val clerk = userType.ref("synthetic-clerk")
    protected val clinician = userType.ref("synthetic-clinician")
    protected val operator = userType.ref("synthetic-operator")
    protected val investigator = userType.ref("synthetic-investigator")

    protected val start: Instant = Instant.parse("2027-01-15T08:00:00Z")
    protected val clock = ScenarioClock(start)

    private lateinit var schema: ScenarioSchema
    private lateinit var relay: AuditRelay
    private val installed = mutableMapOf<DataTypeTemplate, DataType>()
    private val installedLabels = mutableMapOf<DataLabelTemplate, DataLabel>()

    protected lateinit var db: DatabaseHandle
    protected lateinit var stage: DatabaseAuditStage
    protected lateinit var changeChain: AuditChain
    protected lateinit var dataChain: AuditChain
    protected lateinit var audit: DataAudit
    protected lateinit var events: EventAudit
    protected lateinit var search: AuditSearch
    protected lateinit var references: SubjectReferences
    protected lateinit var entryPruner: AuditPruner
    protected lateinit var recordPruner: RecordPruner
    protected lateinit var chainVerifier: AuditVerifier
    protected lateinit var trackingVerifier: TrackingVerifier
    protected lateinit var restricted: SensitivityLevel

    @BeforeEach
    fun wire() {
        schema = ScenarioDatabase.open()
        db = schema.handle
        ClassificationSchema.install(db)
        PipelineSchema.install(db)
        DataAuditSchema.install(db)
        ChangeAuditSchema.install(db)
        EventAuditSchema.install(db)

        stage = DatabaseAuditStage(db, newAead(), clock)
        stage.install()
        ChangeAudit.start(stage, clock)
        restricted = db.transaction {
            val mode = AuditFailureMode.BLOCK
            val level = SensitivityLevel("Restricted", null, 0, mode, RETENTION_DAYS, true, "#FDE68A", "#78350F")
            SensitivityLevel.create(level, admin)
        }

        val chainKey = newAead()
        changeChain = AuditChain(ChangeAudit.CHAIN, db, chainKey)
        dataChain = AuditChain(DataAudit.CHAIN, db, chainKey)
        val eventChain = AuditChain(EventAudit.CHAIN, db, chainKey)
        val chains = listOf(changeChain, dataChain, eventChain)
        for (chain in chains) {
            chain.install()
        }
        val index = DataAuditIndex(db)
        relay = AuditRelay(stage, chains) { entry, sequence -> index.index(entry, sequence) }
        events = EventAudit(stage, { db.transaction { EventHandling.load() } }, clock = clock)

        PrfConfig.register()
        val prfKeys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        val fingerprinter = Fingerprinter(prfKeys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
        val cipher = ReferenceCipher(newAead())
        audit = DataAudit(stage, db, fingerprinter, cipher, { db.transaction { SensitivityPolicy.load() } }, clock)
        search = AuditSearch(changeChain, dataChain, stage, db, fingerprinter, clock, eventChain = eventChain)
        references = SubjectReferences(stage, db, fingerprinter, cipher, clock)
        entryPruner = AuditPruner(dataChain, stage, clock) { index.forget(it) }
        recordPruner = RecordPruner(stage, db, clock)
        chainVerifier = AuditVerifier(chains, null, stage, clock)
        trackingVerifier = TrackingVerifier(dataChain, db)
    }

    @AfterEach
    fun unwire() {
        ChangeAudit.stop()
        if (::schema.isInitialized) {
            schema.close()
        }
    }

    /** The time [number] days after the scenario's start. */
    protected fun day(number: Long): Instant {
        return start.plus(Duration.ofDays(number))
    }

    /** Moves every entry held so far into its chain and indexes it, as an application's relay job does. */
    protected fun relay(): Int {
        return relay.run()
    }

    /** The data type made from [template], created the first time a scenario asks for it. */
    protected fun dataType(template: DataTypeTemplate): DataType {
        val known = installed[template]
        if (known != null) {
            return known
        }
        val created = db.transaction { DataTypeTemplate.install(listOf(template), admin).single() }
        installed[template] = created
        return created
    }

    /** Creates the data type of every template, for a stage that looks for all it can. */
    protected fun everyDataType(): List<DataType> {
        val all = db.transaction { DataTypeTemplate.install(DataTypeTemplate.entries, admin) }
        for (dataType in all) {
            val template = dataType.template
            if (template != null) {
                installed[template] = dataType
            }
        }
        return all
    }

    /** The label made from [template], created the first time a scenario asks for it. */
    protected fun label(template: DataLabelTemplate): DataLabel {
        val known = installedLabels[template]
        if (known != null) {
            return known
        }
        val created = db.transaction { DataLabelTemplate.install(listOf(template), admin).single() }
        installedLabels[template] = created
        return created
    }

    /** Creates the label of every template, which is what a markings stage looks for. */
    protected fun everyLabel(): List<DataLabel> {
        return DataLabelTemplate.entries.map { label(it) }
    }

    /**
     * Adds a level stricter than the ones before it that keeps history for [retentionDays], and puts data of any
     * of [dataTypes], and content that carries any of [labels], at it.
     */
    protected fun level(
        name: String,
        retentionDays: Int?,
        dataTypes: List<DataTypeTemplate> = emptyList(),
        labels: List<DataLabelTemplate> = emptyList(),
    ): SensitivityLevel {
        val typeIds = dataTypes.map { dataType(it).id }
        val labelIds = labels.map { label(it).id }
        val filterParts = mutableListOf<SensitivityFilter>()
        if (typeIds.isNotEmpty()) {
            filterParts.add(SensitivityFilter.anyDataType(typeIds))
        }
        if (labelIds.isNotEmpty()) {
            filterParts.add(SensitivityFilter.anyLabel(labelIds))
        }
        val filter = when (filterParts.size) {
            0 -> null
            1 -> filterParts.single()
            else -> SensitivityFilter.any(filterParts)
        }
        return db.transaction {
            val rank = SensitivityLevel.findAll().maxOf { it.rank } + 1
            val mode = AuditFailureMode.BLOCK
            val level = SensitivityLevel(
                name,
                null,
                rank,
                mode,
                retentionDays,
                false,
                "#FECACA",
                "#7F1D1D",
                filter = filter,
            )
            SensitivityLevel.create(level, admin)
        }
    }

    /** A system outside the application that may receive data handled at [level] or below. */
    protected fun counterparty(name: String, level: SensitivityLevel = restricted): ResourceRef {
        val partner = partnerType.ref(name)
        db.transaction { CounterpartyRating.create(CounterpartyRating(partner.typeId, partner.id, level.id), admin) }
        return partner
    }

    protected fun recognizers(vararg templates: DataTypeTemplate, threshold: Double = DEFAULT_THRESHOLD): StageSpec {
        return StageSpec("Recognizers", StageKind.RECOGNIZERS, threshold, null, templates.toList())
    }

    protected fun model(
        model: ClassificationModel,
        vararg templates: DataTypeTemplate,
        threshold: Double = DEFAULT_THRESHOLD,
    ): StageSpec {
        return StageSpec(model.displayName, StageKind.MODEL, threshold, model, templates.toList())
    }

    /** A stage that reads what a document says about its own handling. It looks for every label template. */
    protected fun markings(threshold: Double = DEFAULT_THRESHOLD): StageSpec {
        return StageSpec("Markings", StageKind.MARKINGS, threshold, null, emptyList())
    }

    /**
     * Defines a pipeline of [stages], publishes it, and returns a classifier of the published version. A stage
     * that lists no data types gets every one it can find, so they are all created first.
     */
    protected fun pipeline(name: String, vararg stages: StageSpec): PipelineClassifier {
        val typeIds = mutableListOf<Set<UUID>>()
        for (stage in stages) {
            if (stage.kind == StageKind.MARKINGS) {
                everyLabel()
            } else if (stage.templates.isEmpty()) {
                everyDataType()
            }
            typeIds.add(stage.templates.map { dataType(it).id }.toSet())
        }

        val version = db.transaction {
            val created = ClassificationPipeline.create(ClassificationPipeline(name, null))
            val draft = PipelineVersion.createDraft(created)
            for ((index, stage) in stages.withIndex()) {
                val row = PipelineStage(draft.id, index + 1, stage.name, stage.threshold, stage.kind, stage.model)
                PipelineStage.define(row, typeIds[index])
            }
            PipelineVersion.publish(draft, clock)
        }
        if (stages.none { it.model != null }) {
            return PipelineClassifier(version, clock)
        }
        return PipelineClassifier(version, clock, ScenarioModels.workers())
    }

    private fun newAead(): Aead {
        return KeysetTemplate.generateNewKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    companion object {
        const val RETENTION_DAYS = 30
        const val DEFAULT_THRESHOLD = 0.5
    }
}
