package org.tekfive.chalk.classification.pipeline

import com.zaxxer.hikari.HikariConfig
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tekfive.chalk.classification.ClassificationFixtures
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.PolicyChanges
import org.tekfive.chalk.classification.RecordedChanges
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.model.ModelWorkerFiles
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@EnabledIfEnvironmentVariable(named = "CHALK_TEST_JDBC_URL", matches = ".+")
class PipelinePostgresTest {
    private val url = System.getenv("CHALK_TEST_JDBC_URL")
    private val user = System.getenv("CHALK_TEST_JDBC_USER")
    private val password = System.getenv("CHALK_TEST_JDBC_PASSWORD")
    private val schema = "pipeline_test_" + UUID.randomUUID().toString().replace("-", "")
    private val admin = ClassificationFixtures.user.ref("synthetic-admin")
    private lateinit var handle: DatabaseHandle

    @BeforeEach
    fun install() {
        adminSql("CREATE SCHEMA $schema")
        val config = HikariConfig()
        config.jdbcUrl = url
        config.username = user
        config.password = password
        config.schema = schema
        handle = DatabaseHandle.open(config)
        ClassificationSchema.install(handle)
        PipelineSchema.install(handle)
        PolicyChanges.recordWith(RecordedChanges())
    }

    @AfterEach
    fun cleanup() {
        PolicyChanges.stopRecording()
        if (::handle.isInitialized) {
            handle.close()
        }
        adminSql("DROP SCHEMA IF EXISTS $schema CASCADE")
    }

    private fun adminSql(sql: String) {
        DriverManager.getConnection(url, user, password).use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun draftWithStage(
        threshold: Double,
        dataTypeIds: Set<UUID> = emptySet(),
        name: String = "Intake",
    ): Pair<ClassificationPipeline, PipelineVersion> {
        val pipeline = ClassificationPipeline.create(ClassificationPipeline(name, null))
        val draft = PipelineVersion.createDraft(pipeline)
        PipelineStage.define(PipelineStage(draft.id, 1, "Identifiers", threshold), dataTypeIds)
        return Pair(pipeline, draft)
    }

    @Test
    fun `installing templates twice creates each data type once and keeps an administrator's changes`() {
        val first = handle.transaction { DataTypeTemplate.install(DataTypeTemplate.entries, admin) }
        handle.transaction {
            val ssn = first.single { it.template == DataTypeTemplate.US_SSN }
            ssn.name = "SSN"
            DataType.update(ssn, admin)
        }

        val second = handle.transaction { DataTypeTemplate.install(DataTypeTemplate.entries, admin) }

        assertEquals(first.map { it.id }, second.map { it.id })
        assertEquals(DataTypeTemplate.entries.size, handle.transaction { DataType.findAll().size })
        val ssn = second.single { it.template == DataTypeTemplate.US_SSN }
        assertEquals("SSN", ssn.name)
        assertEquals(NormalizationRule.DIGITS, ssn.normalizationRule)
        assertEquals(true, ssn.searchable)
    }

    @Test
    fun `an installed data type has its template's category and one defined by hand has none until it is given`() {
        val (installed, defined) = handle.transaction {
            DataTypeTemplate.install(listOf(DataTypeTemplate.US_SSN, DataTypeTemplate.API_KEY), admin)
            DataType.create(DataType("Badge number", null, searchable = false, NormalizationRule.EXACT), admin)
            val stored = DataType.findAll().associateBy { it.name }
            Pair(stored.filterKeys { it != "Badge number" }.values.map { it.category }, stored.getValue("Badge number"))
        }

        assertEquals(setOf(DataCategory.DIRECT_IDENTITY, DataCategory.SECRET), installed.toSet())
        assertEquals(DataCategory.OTHER, defined.category)
    }

    @Test
    fun `a markings stage is published with the labels made from templates, and states them`() {
        val (version, labels) = handle.transaction {
            DataLabelTemplate.install(DataLabelTemplate.entries, admin)
            val both = listOf(DataLabelTemplate.CUI, DataLabelTemplate.CLASSIFIED)
            val installed = DataLabelTemplate.install(both, admin)
            DataLabel.create(DataLabel("Board only", null), admin)
            val pipeline = ClassificationPipeline.create(ClassificationPipeline("Documents", null))
            val draft = PipelineVersion.createDraft(pipeline)
            PipelineStage.define(PipelineStage(draft.id, 1, "Markings", 0.5, StageKind.MARKINGS))
            Pair(PipelineVersion.publish(draft), installed)
        }

        val frozen = version.read().stages.single().labels
        val inspection = PipelineClassifier(version).inspect(
            listOf(ContentPart("header", "CUI//SP-CTI", ContentKind.DOCUMENT_HEADER, page = 1)),
        )

        assertEquals(DataLabelTemplate.entries.map { it.name }.toSet(), frozen.map { it.template }.toSet())
        assertEquals(DataLabelTemplate.entries.size + 1, handle.transaction { DataLabel.findAll().size })
        assertEquals(listOf("CUI", "Classified"), labels.map { it.name })
        assertEquals(setOf(labels.first().id), inspection.classified.labelIds)
    }

    @Test
    fun `a markings stage with no label to look for, or with data types listed, is refused`() {
        val draft = handle.transaction {
            val created = ClassificationPipeline.create(ClassificationPipeline("Documents", null))
            val version = PipelineVersion.createDraft(created)
            PipelineStage.define(PipelineStage(version.id, 1, "Markings", 0.5, StageKind.MARKINGS))
            version
        }
        val ssn = handle.transaction { DataTypeTemplate.install(listOf(DataTypeTemplate.US_SSN), admin).single() }

        assertThrows(IllegalArgumentException::class.java) { handle.transaction { PipelineVersion.publish(draft) } }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction {
                PipelineStage.define(PipelineStage(draft.id, 2, "More", 0.5, StageKind.MARKINGS), setOf(ssn.id))
            }
        }
    }

    @Test
    fun `findings kept in the database are shared by caches with the same secret, and removed by version`() {
        val models = CountingModels()
        val labels = listOf(StageModelLabel("person", UUID(0, 1), "PERSON"))
        val model = StageModel("gliner", 0.3, true, "manifest-1", labels)
        val stage = StageDefinition("Names", 0.5, emptyList(), StageKind.MODEL, model)
        val definition = PipelineDefinition(UUID(0, 9), "Test", 5, 0.35, 0.4, listOf(stage))
        val secret = ByteArray(32) { 3 }
        val otherSecret = ByteArray(32) { 4 }
        val note = mapOf("note" to "Signed, Ada")

        val asked = mutableListOf<Int>()
        val caches = listOf(secret, secret, otherSecret).map { StoredFindingsCache(it) }
        for (cache in caches) {
            val classifier = PipelineClassifier(definition, "digest-1", Clock.systemUTC(), models, cache)
            val found = handle.transaction { classifier.inspect(note) }
            assertEquals(setOf("note"), found.classified.paths)
            asked += models.requests
        }
        val removed = handle.transaction { StoredFindingsCache(secret).removeOfVersion("digest-1") }
        val tomorrow = Instant.now().plus(Duration.ofDays(1))
        val removedLater = handle.transaction { StoredFindingsCache(secret).removeExaminedBefore(tomorrow) }

        assertEquals(listOf(1, 1, 2), asked)
        assertEquals(listOf(2, 0), listOf(removed, removedLater))
    }

    @Test
    fun `a published version classifies values and names itself as the source`() {
        val (version, cardId) = handle.transaction {
            val dataTypes = DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val (_, draft) = draftWithStage(0.5)
            val published = PipelineVersion.publish(draft)
            Pair(published, dataTypes.single { it.template == DataTypeTemplate.CREDIT_CARD }.id)
        }

        val found = PipelineClassifier(version).classify(mapOf("x" to "4111 1111 1111 1111"))

        assertEquals(setOf(cardId), found.dataTypeIdsAt("x"))
        val source = found.fields.single().source as ClassificationSource.Detected
        assertEquals(version.digest, source.classifierVersion)
        assertEquals(1, version.number)
        assertEquals(version.id, handle.transaction { PipelineVersion.findByDigest(source.classifierVersion) }?.id)
    }

    @Test
    fun `a stage that lists data types looks for no others`() {
        val (version, ssnId) = handle.transaction {
            val dataTypes = DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val ssn = dataTypes.single { it.template == DataTypeTemplate.US_SSN }
            val (_, draft) = draftWithStage(0.5, setOf(ssn.id))
            Pair(PipelineVersion.publish(draft), ssn.id)
        }

        val found = PipelineClassifier(version).classify(
            mapOf("a" to "536-12-3456", "b" to "4111 1111 1111 1111"),
        )

        assertEquals(setOf(ssnId), found.dataTypeIds)
        assertEquals(setOf("a"), found.paths)
    }

    @Test
    fun `a stage cannot be published with a data type that has no template`() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            handle.transaction {
                val badge = DataType("Badge", null, searchable = false, NormalizationRule.EXACT)
                val custom = DataType.create(badge, admin)
                val (_, draft) = draftWithStage(0.5, setOf(custom.id))
                PipelineVersion.publish(draft)
            }
        }

        assertEquals(
            "Stage 'Identifiers' lists data type 'Badge', which has no template to recognize it.",
            error.message,
        )
    }

    @Test
    fun `a version changed after it was published refuses to run`() {
        val version = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val (_, draft) = draftWithStage(0.5)
            PipelineVersion.publish(draft)
        }
        adminSql(
            "UPDATE $schema.classification_pipeline_versions " +
                "SET definition = replace(definition, '0.5', '0.99')",
        )

        val changed = handle.transaction { PipelineVersion.findById(version.id) }
            ?: error("The version is missing")

        assertThrows(IllegalStateException::class.java) { changed.read() }
        assertThrows(IllegalStateException::class.java) { PipelineClassifier(changed) }
    }

    @Test
    fun `a data type a stage lists and a pipeline that has versions cannot be deleted`() {
        val (pipeline, ssn) = handle.transaction {
            val dataTypes = DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val listed = dataTypes.single { it.template == DataTypeTemplate.US_SSN }
            val (created, draft) = draftWithStage(0.5, setOf(listed.id))
            PipelineVersion.publish(draft)
            Pair(created, listed)
        }

        assertThrows(Exception::class.java) { handle.transaction { DataType.delete(ssn, admin) } }
        assertThrows(Exception::class.java) { handle.transaction { ClassificationPipeline.delete(pipeline) } }

        assertEquals(1, handle.transaction { PipelineVersion.latest(pipeline.id) }?.number)
        assertEquals(ssn.id, handle.transaction { DataType.findById(ssn.id) }?.id)
    }

    @Test
    fun `a published model stage holds the model's labels for the data types that are installed`() {
        val templates = listOf(DataTypeTemplate.PERSON, DataTypeTemplate.LOCATION, DataTypeTemplate.US_SSN)
        val (version, ids) = handle.transaction {
            val installed = DataTypeTemplate.install(templates, admin).associate { it.template to it.id }
            val pipeline = ClassificationPipeline.create(ClassificationPipeline("Notes", null))
            val draft = PipelineVersion.createDraft(pipeline)
            val stage = PipelineStage(draft.id, 1, "Names", 0.5, StageKind.MODEL, ClassificationModel.GLINER)
            PipelineStage.define(stage)
            Pair(PipelineVersion.publish(draft), installed)
        }

        val stage = version.read().stages.single()

        val model = stage.model
            ?: error("The stage has no model")
        assertEquals(StageKind.MODEL, stage.kind)
        assertEquals("gliner", model.key)
        assertEquals(true, model.isPrompted)
        assertEquals(ModelWorkerFiles.manifestDigest(), model.manifestDigest)
        assertEquals(
            listOf(
                "person" to ids[DataTypeTemplate.PERSON],
                "address" to ids[DataTypeTemplate.LOCATION],
                "location" to ids[DataTypeTemplate.LOCATION],
                "postal code" to ids[DataTypeTemplate.LOCATION],
                "social security number" to ids[DataTypeTemplate.US_SSN],
            ),
            model.labels.map { it.label to it.dataTypeId },
        )
    }

    @Test
    fun `a model stage looks only for the data types it lists and refuses one its model does not know`() {
        val (listed, unknownDraft) = handle.transaction {
            val installed = DataTypeTemplate.install(DataTypeTemplate.entries, admin).associateBy { it.template }
            val names = ClassificationPipeline.create(ClassificationPipeline("Names", null))
            val namesDraft = PipelineVersion.createDraft(names)
            val person = installed.getValue(DataTypeTemplate.PERSON)
            PipelineStage.define(
                PipelineStage(namesDraft.id, 1, "Names", 0.5, StageKind.MODEL, ClassificationModel.SPACY),
                setOf(person.id),
            )
            val clinical = ClassificationPipeline.create(ClassificationPipeline("Clinical", null))
            val clinicalDraft = PipelineVersion.createDraft(clinical)
            PipelineStage.define(
                PipelineStage(clinicalDraft.id, 1, "Terms", 0.5, StageKind.MODEL, ClassificationModel.MEDICAL),
                setOf(installed.getValue(DataTypeTemplate.US_SSN).id),
            )
            Pair(PipelineVersion.publish(namesDraft), clinicalDraft)
        }

        assertEquals(listOf("PERSON"), listed.read().stages.single().model?.labels?.map { it.label })
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.publish(unknownDraft) }
        }
    }

    @Test
    fun `a stage's kind and its model have to agree`() {
        val draft = handle.transaction {
            val pipeline = ClassificationPipeline.create(ClassificationPipeline("Intake", null))
            PipelineVersion.createDraft(pipeline)
        }

        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineStage.define(PipelineStage(draft.id, 1, "Names", 0.5, StageKind.MODEL)) }
        }
        // Stored without `define`, so only the table's own rule stands in the way.
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineStage.create(
                    PipelineStage(draft.id, 2, "Names", 0.5, StageKind.RECOGNIZERS, ClassificationModel.GLINER),
                )
            }
        }
        assertEquals(0, handle.transaction { PipelineStage.findByVersion(draft.id).size })
    }

    @Test
    fun `draft lifecycle supports context edits, stage define, updateStage, remove, and publish`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val (pipeline, ssn, card) = handle.transaction {
            val installed = DataTypeTemplate.install(DataTypeTemplate.entries, admin).associateBy { it.template }
            val created = ClassificationPipeline.create(ClassificationPipeline("Intake", "Primary"))
            Triple(
                created,
                installed.getValue(DataTypeTemplate.US_SSN),
                installed.getValue(DataTypeTemplate.CREDIT_CARD),
            )
        }

        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.createDraft(pipeline, contextWindow = -1) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.createDraft(pipeline, contextBoost = 1.5) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.createDraft(pipeline, contextFloor = -0.1) }
        }

        val draft = handle.transaction { PipelineVersion.createDraft(pipeline) }

        assertEquals(1, draft.number)
        assertEquals(PipelineVersionStatus.DRAFT, draft.status)
        assertEquals(PipelineVersion.DEFAULT_CONTEXT_WINDOW, draft.contextWindow)
        assertEquals(PipelineVersion.DEFAULT_CONTEXT_BOOST, draft.contextBoost)
        assertEquals(PipelineVersion.DEFAULT_CONTEXT_FLOOR, draft.contextFloor)
        assertNull(draft.digest)
        assertNull(draft.definition)
        assertNull(draft.publishedAt)
        assertNull(draft.archivedAt)
        assertEquals(draft.id, handle.transaction { PipelineVersion.findDraft(pipeline.id) }?.id)
        assertNull(handle.transaction { PipelineVersion.findPublished(pipeline.id) })
        assertEquals(draft.id, handle.transaction { PipelineVersion.latest(pipeline.id) }?.id)
        assertThrows(IllegalStateException::class.java) { draft.read() }
        assertThrows(IllegalStateException::class.java) { PipelineClassifier(draft) }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.createDraft(pipeline) } }

        val (stageOne, stageTwo) = handle.transaction {
            val first = PipelineStage.define(PipelineStage(draft.id, 1, "SSN", 0.5), setOf(ssn.id))
            val second = PipelineStage.define(PipelineStage(draft.id, 2, "Temporary", 0.6))
            Pair(first, second)
        }
        assertEquals(
            listOf(stageOne.id, stageTwo.id),
            handle.transaction { PipelineStage.findByVersion(draft.id).map { it.id } },
        )
        assertEquals(setOf(ssn.id), handle.transaction { PipelineStage.dataTypeIds(stageOne.id) })

        handle.transaction {
            stageOne.name = "Identifiers"
            stageOne.scoreThreshold = 0.7
            PipelineStage.updateStage(stageOne, setOf(ssn.id, card.id))
            PipelineStage.remove(stageTwo)
        }
        val updatedStage = handle.transaction { PipelineStage.findByVersion(draft.id).single() }
        assertEquals("Identifiers", updatedStage.name)
        assertEquals(0.7, updatedStage.scoreThreshold)
        assertEquals(setOf(ssn.id, card.id), handle.transaction { PipelineStage.dataTypeIds(updatedStage.id) })

        // Updating without dataTypeIds keeps existing listed data types intact.
        handle.transaction {
            updatedStage.position = 3
            PipelineStage.updateStage(updatedStage)
        }
        assertEquals(3, handle.transaction { PipelineStage.findByVersion(draft.id).single().position })
        assertEquals(setOf(ssn.id, card.id), handle.transaction { PipelineStage.dataTypeIds(updatedStage.id) })

        val updatedDraft = handle.transaction {
            draft.contextWindow = 8
            draft.contextBoost = 0.25
            draft.contextFloor = 0.5
            PipelineVersion.updateDraft(draft)
        }
        assertEquals(8, updatedDraft.contextWindow)
        assertEquals(0.25, updatedDraft.contextBoost)
        assertEquals(0.5, updatedDraft.contextFloor)

        val published = handle.transaction { PipelineVersion.publish(updatedDraft, Clock.fixed(t1, ZoneOffset.UTC)) }
        assertEquals(draft.id, published.id)
        assertEquals(1, published.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, published.status)
        assertEquals(t1, published.publishedAt)
        assertNull(published.archivedAt)
        assertNull(handle.transaction { PipelineVersion.findDraft(pipeline.id) })
        assertEquals(published.id, handle.transaction { PipelineVersion.findPublished(pipeline.id) }?.id)

        val frozen = published.read()
        assertEquals(pipeline.id, frozen.pipelineId)
        assertEquals("Intake", frozen.name)
        assertEquals(8, frozen.contextWindow)
        assertEquals(0.25, frozen.contextBoost)
        assertEquals(0.5, frozen.contextFloor)
        assertEquals("Identifiers", frozen.stages.single().name)
        assertEquals(0.7, frozen.stages.single().scoreThreshold)
        assertEquals(setOf(ssn.id, card.id), frozen.stages.single().dataTypes.map { it.dataTypeId }.toSet())
    }

    @Test
    fun `createDraftFrom clones context settings, stages, and data types without modifying the source version`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")
        val values = mapOf("contact" to "pat.example@clinic.example")

        val (pipeline, v1, ssn, email) = handle.transaction {
            val installed = DataTypeTemplate.install(DataTypeTemplate.entries, admin).associateBy { it.template }
            val ssnType = installed.getValue(DataTypeTemplate.US_SSN)
            val emailType = installed.getValue(DataTypeTemplate.EMAIL_ADDRESS)
            val created = ClassificationPipeline.create(ClassificationPipeline("Intake", null))
            val draft1 = PipelineVersion.createDraft(created, contextWindow = 7, contextBoost = 0.2, contextFloor = 0.3)
            PipelineStage.define(PipelineStage(draft1.id, 1, "Emails", 0.5), setOf(emailType.id))
            PipelineStage.define(PipelineStage(draft1.id, 2, "SSNs", 0.6), setOf(ssnType.id))
            val published1 = PipelineVersion.publish(draft1, Clock.fixed(t1, ZoneOffset.UTC))
            Quad(created, published1, ssnType, emailType)
        }

        val draft2 = handle.transaction { PipelineVersion.createDraftFrom(v1) }
        assertEquals(2, draft2.number)
        assertEquals(PipelineVersionStatus.DRAFT, draft2.status)
        assertEquals(7, draft2.contextWindow)
        assertEquals(0.2, draft2.contextBoost)
        assertEquals(0.3, draft2.contextFloor)
        assertNull(draft2.digest)
        assertNull(draft2.definition)

        val v1Stages = handle.transaction { PipelineStage.findByVersion(v1.id) }
        val v2Stages = handle.transaction { PipelineStage.findByVersion(draft2.id) }
        assertEquals(2, v2Stages.size)
        assertNotEquals(v1Stages[0].id, v2Stages[0].id)
        assertNotEquals(v1Stages[1].id, v2Stages[1].id)
        assertEquals(listOf("Emails", "SSNs"), v2Stages.map { it.name })
        assertEquals(setOf(email.id), handle.transaction { PipelineStage.dataTypeIds(v2Stages[0].id) })
        assertEquals(setOf(ssn.id), handle.transaction { PipelineStage.dataTypeIds(v2Stages[1].id) })

        // Editing draft v2 leaves v1's stages and context settings untouched.
        handle.transaction {
            draft2.contextWindow = 2
            PipelineVersion.updateDraft(draft2)
            val emailStage = v2Stages[0]
            emailStage.scoreThreshold = 0.9
            PipelineStage.updateStage(emailStage)
            PipelineStage.remove(v2Stages[1])
        }
        assertEquals(7, handle.transaction { PipelineVersion.findById(v1.id) }?.contextWindow)
        assertEquals(2, handle.transaction { PipelineStage.findByVersion(v1.id).size })
        assertEquals(setOf("contact"), PipelineClassifier(v1).classify(values).paths)

        // Cannot create a second draft while draft2 exists.
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.createDraftFrom(v1) } }

        val v2 = handle.transaction { PipelineVersion.publish(draft2, Clock.fixed(t2, ZoneOffset.UTC)) }
        val reloadedV1 = handle.transaction { PipelineVersion.findById(v1.id) }
            ?: error("Version 1 is missing")

        assertEquals(PipelineVersionStatus.PUBLISHED, v2.status)
        assertEquals(t2, v2.publishedAt)
        assertNull(v2.archivedAt)
        assertEquals(PipelineVersionStatus.ARCHIVED, reloadedV1.status)
        assertEquals(t1, reloadedV1.publishedAt)
        assertEquals(t2, reloadedV1.archivedAt)
        assertEquals(
            listOf(v2.id, reloadedV1.id),
            handle.transaction { PipelineVersion.findByPipeline(pipeline.id).map { it.id } },
        )

        // Both archived v1 and published v2 classify according to their respective frozen definitions.
        assertEquals(setOf("contact"), PipelineClassifier(reloadedV1).classify(values).paths)
        assertEquals(emptySet<String>(), PipelineClassifier(v2).classify(values).paths)

        // Cloning from an archived version also works once no draft exists.
        val draft3 = handle.transaction { PipelineVersion.createDraftFrom(reloadedV1) }
        assertEquals(3, draft3.number)
        assertEquals(7, draft3.contextWindow)
        assertEquals(2, handle.transaction { PipelineStage.findByVersion(draft3.id).size })
    }

    @Test
    fun `discardDraft removes the draft, cascades stages, and releases data type references`() {
        val (pipeline, draft, ssn) = handle.transaction {
            val ssnType = DataTypeTemplate.install(listOf(DataTypeTemplate.US_SSN), admin).single()
            val (created, createdDraft) = draftWithStage(0.5, setOf(ssnType.id))
            PipelineStage.define(PipelineStage(createdDraft.id, 2, "Extra", 0.6))
            Triple(created, createdDraft, ssnType)
        }

        assertThrows(Exception::class.java) { handle.transaction { DataType.delete(ssn, admin) } }

        handle.transaction { PipelineVersion.discardDraft(draft) }

        assertNull(handle.transaction { PipelineVersion.findById(draft.id) })
        assertNull(handle.transaction { PipelineVersion.findDraft(pipeline.id) })
        assertEquals(0, handle.transaction { PipelineStage.findByVersion(draft.id).size })
        assertEquals(
            emptyList<UUID>(),
            handle.transaction { PipelineVersion.findByPipeline(pipeline.id).map { it.id } },
        )

        // With the draft and its stage removed, the data type can now be deleted.
        handle.transaction { DataType.delete(ssn, admin) }
        assertNull(handle.transaction { DataType.findById(ssn.id) })

        val recreated = handle.transaction { PipelineVersion.createDraft(pipeline) }
        assertEquals(1, recreated.number)
        assertEquals(PipelineVersionStatus.DRAFT, recreated.status)
    }

    @Test
    fun `archiving a published version keeps it runnable and findByDigest returns the earliest published version`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")
        val t3 = Instant.parse("2026-04-03T10:00:00Z")
        val values = mapOf("contact" to "pat.example@clinic.example")

        val (pipeline, v1) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val (created, draft) = draftWithStage(0.5)
            Pair(created, PipelineVersion.publish(draft, Clock.fixed(t1, ZoneOffset.UTC)))
        }
        val v1Digest = requireNotNull(v1.digest)

        val archivedV1 = handle.transaction { PipelineVersion.archive(v1, Clock.fixed(t2, ZoneOffset.UTC)) }
        assertEquals(PipelineVersionStatus.ARCHIVED, archivedV1.status)
        assertEquals(t1, archivedV1.publishedAt)
        assertEquals(t2, archivedV1.archivedAt)
        assertNull(handle.transaction { PipelineVersion.findPublished(pipeline.id) })
        assertEquals(setOf("contact"), PipelineClassifier(archivedV1).classify(values).paths)
        assertEquals(archivedV1.id, handle.transaction { PipelineVersion.findByDigest(v1Digest) }?.id)

        val v2 = handle.transaction {
            val draft2 = PipelineVersion.createDraftFrom(archivedV1)
            PipelineVersion.publish(draft2, Clock.fixed(t3, ZoneOffset.UTC))
        }
        assertEquals(2, v2.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, v2.status)
        assertEquals(t3, v2.publishedAt)
        assertNull(v2.archivedAt)
        assertEquals(v1Digest, v2.digest)
        assertEquals(archivedV1.id, handle.transaction { PipelineVersion.findByDigest(v1Digest) }?.id)
    }

    @Test
    fun `immutability guards reject version and stage mutations on published and archived versions`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")

        val (v1, v1Stage, draft2, draft2Stage) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val (_, draft1) = draftWithStage(0.5)
            val stage1 = PipelineStage.findByVersion(draft1.id).single()
            val published1 = PipelineVersion.publish(draft1, Clock.fixed(t1, ZoneOffset.UTC))
            val nextDraft = PipelineVersion.createDraftFrom(published1)
            val stage2 = PipelineStage.findByVersion(nextDraft.id).single()
            Quad(published1, stage1, nextDraft, stage2)
        }

        // Draft cannot be archived.
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.archive(draft2) } }

        // Published version refuses version and stage mutations.
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.updateDraft(v1) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.discardDraft(v1) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(v1) } }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineStage.define(PipelineStage(v1.id, 2, "Extra", 0.5)) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction {
                v1Stage.scoreThreshold = 0.8
                PipelineStage.updateStage(v1Stage)
            }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineStage.remove(v1Stage) } }

        val published2 = handle.transaction { PipelineVersion.publish(draft2, Clock.fixed(t2, ZoneOffset.UTC)) }
        val archivedV1 = handle.transaction { PipelineVersion.findById(v1.id) }
            ?: error("Version 1 is missing")

        // Stale draft reference is now published, so draft and stage mutations must fail.
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.updateDraft(draft2) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.discardDraft(draft2) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(draft2) } }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineStage.define(PipelineStage(draft2.id, 2, "Extra", 0.5)) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction {
                draft2Stage.scoreThreshold = 0.8
                PipelineStage.updateStage(draft2Stage)
            }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineStage.remove(draft2Stage) } }

        // Archived version refuses every version and stage mutation.
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.updateDraft(archivedV1) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.discardDraft(archivedV1) }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(archivedV1) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.archive(archivedV1) } }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineStage.define(PipelineStage(archivedV1.id, 2, "Extra", 0.5)) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineStage.updateStage(v1Stage) }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineStage.remove(v1Stage) } }

        assertEquals(PipelineVersionStatus.PUBLISHED, published2.status)
        assertEquals(PipelineVersionStatus.ARCHIVED, archivedV1.status)
    }

    @Test
    fun `database enforces single draft, single published, context bounds, and status snapshot constraints`() {
        val now = Instant.parse("2026-04-01T10:00:00Z")
        val (pipelineA, pipelineB, sample) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val (a, draftA) = draftWithStage(0.5, name = "First")
            val b = ClassificationPipeline.create(ClassificationPipeline("Second", null))
            val published = PipelineVersion.publish(draftA, Clock.fixed(now, ZoneOffset.UTC))
            Triple(a, b, published)
        }
        val digest = requireNotNull(sample.digest)
        val definition = requireNotNull(sample.definition)

        val draftA = handle.transaction { PipelineVersion.createDraft(pipelineA) }
        val draftB = handle.transaction { PipelineVersion.createDraft(pipelineB) }
        assertEquals(PipelineVersionStatus.DRAFT, draftA.status)
        assertEquals(PipelineVersionStatus.DRAFT, draftB.status)

        // Direct inserts bypass Kotlin guards so PostgreSQL indexes and check constraints are exercised directly.
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(PipelineVersion(pipelineA.id, 99, PipelineVersionStatus.DRAFT))
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineA.id,
                        98,
                        PipelineVersionStatus.PUBLISHED,
                        digest = digest,
                        definition = definition,
                        publishedAt = now,
                    ),
                )
            }
        }
        // Multiple archived rows for the same pipeline are permitted.
        handle.transaction {
            PipelineVersion.create(
                PipelineVersion(
                    pipelineA.id,
                    90,
                    PipelineVersionStatus.ARCHIVED,
                    digest = digest,
                    definition = definition,
                    publishedAt = now,
                    archivedAt = now,
                ),
            )
            PipelineVersion.create(
                PipelineVersion(
                    pipelineA.id,
                    91,
                    PipelineVersionStatus.ARCHIVED,
                    digest = digest,
                    definition = definition,
                    publishedAt = now,
                    archivedAt = now,
                ),
            )
        }

        // Context bounds and status/snapshot/timestamp check constraints on a fresh pipeline.
        val pipelineC = handle.transaction {
            ClassificationPipeline.create(ClassificationPipeline("Third", null))
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 1, PipelineVersionStatus.DRAFT, contextWindow = -1),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 2, PipelineVersionStatus.DRAFT, contextBoost = 1.1),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 3, PipelineVersionStatus.DRAFT, contextFloor = -0.1),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 10, PipelineVersionStatus.DRAFT, digest = digest),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 11, PipelineVersionStatus.DRAFT, definition = definition),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 12, PipelineVersionStatus.DRAFT, publishedAt = now),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineC.id, 13, PipelineVersionStatus.DRAFT, archivedAt = now),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        14,
                        PipelineVersionStatus.PUBLISHED,
                        digest = null,
                        definition = definition,
                        publishedAt = now,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        15,
                        PipelineVersionStatus.PUBLISHED,
                        digest = digest,
                        definition = null,
                        publishedAt = now,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        16,
                        PipelineVersionStatus.PUBLISHED,
                        digest = digest,
                        definition = definition,
                        publishedAt = null,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        17,
                        PipelineVersionStatus.PUBLISHED,
                        digest = digest,
                        definition = definition,
                        publishedAt = now,
                        archivedAt = now,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        18,
                        PipelineVersionStatus.ARCHIVED,
                        digest = null,
                        definition = definition,
                        publishedAt = now,
                        archivedAt = now,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        19,
                        PipelineVersionStatus.ARCHIVED,
                        digest = digest,
                        definition = definition,
                        publishedAt = now,
                        archivedAt = null,
                    ),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        20,
                        PipelineVersionStatus.ARCHIVED,
                        digest = digest,
                        definition = definition,
                        publishedAt = null,
                        archivedAt = now,
                    ),
                )
            }
        }
        assertEquals(0, handle.transaction { PipelineVersion.findByPipeline(pipelineC.id).size })
    }

    @Test
    fun `a classification pipeline defaults icon to null, saves it on create, updates, and clears it`() {
        val (withIcon, withoutIcon) = handle.transaction {
            val first = ClassificationPipeline.create(ClassificationPipeline("Intake", null, icon = "workflow"))
            val second = ClassificationPipeline.create(ClassificationPipeline("Archive", null))
            Pair(first, second)
        }

        assertEquals("workflow", handle.transaction { ClassificationPipeline.findById(withIcon.id) }?.icon)
        assertNull(handle.transaction { ClassificationPipeline.findById(withoutIcon.id) }?.icon)

        handle.transaction {
            withIcon.icon = "shield-check"
            ClassificationPipeline.update(withIcon)
        }
        assertEquals("shield-check", handle.transaction { ClassificationPipeline.findById(withIcon.id) }?.icon)

        handle.transaction {
            withIcon.icon = null
            ClassificationPipeline.update(withIcon)
        }
        assertNull(handle.transaction { ClassificationPipeline.findById(withIcon.id) }?.icon)
    }

    @Test
    fun `defaultPipeline defaults to false, switches via setDefault, and allows at most one default in the database`() {
        val (first, second) = handle.transaction {
            val a = ClassificationPipeline.create(ClassificationPipeline("Intake", null))
            val b = ClassificationPipeline.create(ClassificationPipeline("Review", null))
            Pair(a, b)
        }

        assertEquals(false, first.defaultPipeline)
        assertEquals(false, second.defaultPipeline)
        assertNull(handle.transaction { ClassificationPipeline.findDefault() })

        val setFirst = handle.transaction { ClassificationPipeline.setDefault(first) }
        assertEquals(true, setFirst.defaultPipeline)
        assertEquals(first.id, handle.transaction { ClassificationPipeline.findDefault() }?.id)

        // Setting the same pipeline again stays idempotent.
        val setFirstAgain = handle.transaction { ClassificationPipeline.setDefault(first) }
        assertEquals(first.id, setFirstAgain.id)
        assertEquals(true, setFirstAgain.defaultPipeline)

        // Switching to a second pipeline clears the first atomically.
        val setSecond = handle.transaction { ClassificationPipeline.setDefault(second) }
        val reloadedFirst = handle.transaction { ClassificationPipeline.findById(first.id) }
            ?: error("First pipeline is missing")
        assertEquals(true, setSecond.defaultPipeline)
        assertEquals(false, reloadedFirst.defaultPipeline)
        assertEquals(second.id, handle.transaction { ClassificationPipeline.findDefault() }?.id)

        // Direct insert with defaultPipeline = true while another default exists is rejected by PostgreSQL.
        assertThrows(Exception::class.java) {
            handle.transaction {
                ClassificationPipeline.create(ClassificationPipeline("Duplicate Default", null, defaultPipeline = true))
            }
        }
        assertEquals(second.id, handle.transaction { ClassificationPipeline.findDefault() }?.id)
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
