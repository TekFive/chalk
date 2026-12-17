package org.tekfive.chalk.classification.pipeline

import org.tekfive.chalk.classification.ClassificationFixtures
import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.PolicyChanges
import org.tekfive.chalk.classification.RecordedChanges
import com.zaxxer.hikari.HikariConfig
import org.tekfive.chalk.classification.ClassificationSchema
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.DataLabel
import org.tekfive.chalk.classification.DataLabelTemplate
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.Recognizer
import org.tekfive.chalk.classification.recognizer.RecognizerKind
import org.tekfive.chalk.classification.recognizer.ScoredPattern
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.model.ModelWorkerFiles
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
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

    private fun pipelineWithStage(threshold: Double, dataTypeIds: Set<UUID> = emptySet()): ClassificationPipeline {
        val pipeline = ClassificationPipeline.create(ClassificationPipeline("Intake", null))
        PipelineStage.define(PipelineStage(pipeline.id, 1, "Identifiers", threshold), dataTypeIds)
        return pipeline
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
            PipelineStage.define(PipelineStage(pipeline.id, 1, "Markings", 0.5, StageKind.MARKINGS))
            Pair(PipelineVersion.publish(pipeline), installed)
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
        val pipeline = handle.transaction {
            val created = ClassificationPipeline.create(ClassificationPipeline("Documents", null))
            PipelineStage.define(PipelineStage(created.id, 1, "Markings", 0.5, StageKind.MARKINGS))
            created
        }
        val ssn = handle.transaction { DataTypeTemplate.install(listOf(DataTypeTemplate.US_SSN), admin).single() }

        assertThrows(IllegalArgumentException::class.java) { handle.transaction { PipelineVersion.publish(pipeline) } }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction {
                PipelineStage.define(PipelineStage(pipeline.id, 2, "More", 0.5, StageKind.MARKINGS), setOf(ssn.id))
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
            val published = PipelineVersion.publish(pipelineWithStage(0.5))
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
    fun `an edited pipeline changes nothing until it is published again`() {
        val values = mapOf("contact" to "pat.example@clinic.example")
        val (pipeline, first) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val created = pipelineWithStage(0.5)
            Pair(created, PipelineVersion.publish(created))
        }
        handle.transaction {
            val stage = PipelineStage.findByPipeline(pipeline.id).single()
            stage.scoreThreshold = 0.9
            PipelineStage.update(stage)
        }

        val stored = handle.transaction { PipelineVersion.findById(first.id) }
            ?: error("The first version is missing")
        assertEquals(setOf("contact"), PipelineClassifier(stored).classify(values).paths)

        val second = handle.transaction { PipelineVersion.publish(pipeline) }
        val again = handle.transaction { PipelineVersion.publish(pipeline) }

        assertEquals(2, second.number)
        assertNotEquals(first.digest, second.digest)
        assertEquals(second.id, again.id)
        assertEquals(emptySet<String>(), PipelineClassifier(second).classify(values).paths)
    }

    @Test
    fun `a stage that lists data types looks for no others`() {
        val (version, ssnId) = handle.transaction {
            val dataTypes = DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val ssn = dataTypes.single { it.template == DataTypeTemplate.US_SSN }
            Pair(PipelineVersion.publish(pipelineWithStage(0.5, setOf(ssn.id))), ssn.id)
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
                PipelineVersion.publish(pipelineWithStage(0.5, setOf(custom.id)))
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
            PipelineVersion.publish(pipelineWithStage(0.5))
        }
        adminSql(
            "UPDATE $schema.classification_pipeline_versions " +
                "SET definition = replace(definition, '0.5', '0.99')",
        )

        val changed = handle.transaction { PipelineVersion.findById(version.id) }
            ?: error("The version is missing")

        assertThrows(IllegalStateException::class.java) { PipelineClassifier(changed) }
    }

    @Test
    fun `a data type a stage lists and a pipeline that has versions cannot be deleted`() {
        val (pipeline, ssn) = handle.transaction {
            val dataTypes = DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val listed = dataTypes.single { it.template == DataTypeTemplate.US_SSN }
            val created = pipelineWithStage(0.5, setOf(listed.id))
            PipelineVersion.publish(created)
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
            val stage = PipelineStage(pipeline.id, 1, "Names", 0.5, StageKind.MODEL, ClassificationModel.GLINER)
            PipelineStage.define(stage)
            Pair(PipelineVersion.publish(pipeline), installed)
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
        val (listed, unknown) = handle.transaction {
            val installed = DataTypeTemplate.install(DataTypeTemplate.entries, admin).associateBy { it.template }
            val names = ClassificationPipeline.create(ClassificationPipeline("Names", null))
            val person = installed.getValue(DataTypeTemplate.PERSON)
            PipelineStage.define(
                PipelineStage(names.id, 1, "Names", 0.5, StageKind.MODEL, ClassificationModel.SPACY),
                setOf(person.id),
            )
            val clinical = ClassificationPipeline.create(ClassificationPipeline("Clinical", null))
            PipelineStage.define(
                PipelineStage(clinical.id, 1, "Terms", 0.5, StageKind.MODEL, ClassificationModel.MEDICAL),
                setOf(installed.getValue(DataTypeTemplate.US_SSN).id),
            )
            Pair(PipelineVersion.publish(names), clinical)
        }

        assertEquals(listOf("PERSON"), listed.read().stages.single().model?.labels?.map { it.label })
        assertThrows(IllegalArgumentException::class.java) { handle.transaction { PipelineVersion.publish(unknown) } }
    }

    @Test
    fun `a stage's kind and its model have to agree`() {
        val pipeline = handle.transaction { ClassificationPipeline.create(ClassificationPipeline("Intake", null)) }

        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineStage.define(PipelineStage(pipeline.id, 1, "Names", 0.5, StageKind.MODEL)) }
        }
        // Stored without `define`, so only the table's own rule stands in the way.
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineStage.create(
                    PipelineStage(pipeline.id, 2, "Names", 0.5, StageKind.RECOGNIZERS, ClassificationModel.GLINER),
                )
            }
        }
        assertEquals(0, handle.transaction { PipelineStage.findByPipeline(pipeline.id).size })
    }

    @Test
    fun `draft versions can be created, edited, discarded, and never classify or resolve by digest`() {
        val (pipeline, other) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val first = pipelineWithStage(0.5)
            val second = ClassificationPipeline.create(ClassificationPipeline("Other", null))
            PipelineStage.define(PipelineStage(second.id, 1, "OtherStage", 0.5))
            Pair(first, second)
        }

        val draft = handle.transaction { PipelineVersion.createDraft(pipeline) }

        assertEquals(1, draft.number)
        assertEquals(PipelineVersionStatus.DRAFT, draft.status)
        assertNull(draft.publishedAt)
        assertNull(draft.archivedAt)
        assertEquals(draft.id, handle.transaction { PipelineVersion.findDraft(pipeline.id) }?.id)
        assertNull(handle.transaction { PipelineVersion.findPublished(pipeline.id) })
        assertEquals(draft.id, handle.transaction { PipelineVersion.latest(pipeline.id) }?.id)
        assertEquals(listOf(draft.id), handle.transaction { PipelineVersion.findByPipeline(pipeline.id).map { it.id } })
        assertNull(handle.transaction { PipelineVersion.findByDigest(draft.digest) })

        assertThrows(IllegalStateException::class.java) { PipelineClassifier(draft) }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.createDraft(pipeline) } }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.createDraft(other, draft.read()) }
        }

        handle.transaction {
            val stage = PipelineStage.findByPipeline(pipeline.id).single()
            stage.scoreThreshold = 0.85
            PipelineStage.update(stage)
        }
        val savedFromPipeline = handle.transaction { PipelineVersion.saveDraft(draft, pipeline) }

        assertEquals(draft.id, savedFromPipeline.id)
        assertEquals(1, savedFromPipeline.number)
        assertEquals(PipelineVersionStatus.DRAFT, savedFromPipeline.status)
        assertNull(savedFromPipeline.publishedAt)
        assertNull(savedFromPipeline.archivedAt)
        assertNotEquals(draft.digest, savedFromPipeline.digest)
        assertEquals(0.85, savedFromPipeline.read().stages.single().scoreThreshold)

        val customDefinition = PipelineDefinition(
            pipelineId = pipeline.id,
            name = pipeline.name,
            contextWindow = 3,
            contextBoost = 0.2,
            contextFloor = 0.3,
            stages = savedFromPipeline.read().stages,
        )
        val savedFromDefinition = handle.transaction { PipelineVersion.saveDraft(savedFromPipeline, customDefinition) }

        assertEquals(3, savedFromDefinition.read().contextWindow)
        assertNotEquals(savedFromPipeline.digest, savedFromDefinition.digest)
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(savedFromDefinition, other) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            val wrongDefinition = PipelineDefinition(other.id, other.name, 5, 0.35, 0.4, emptyList())
            handle.transaction { PipelineVersion.saveDraft(savedFromDefinition, wrongDefinition) }
        }

        handle.transaction { PipelineVersion.discardDraft(savedFromDefinition) }

        assertNull(handle.transaction { PipelineVersion.findById(draft.id) })
        assertNull(handle.transaction { PipelineVersion.findDraft(pipeline.id) })
        assertEquals(
            emptyList<UUID>(),
            handle.transaction { PipelineVersion.findByPipeline(pipeline.id).map { it.id } },
        )

        val recreated = handle.transaction { PipelineVersion.createDraft(pipeline) }
        assertEquals(1, recreated.number)
        assertEquals(PipelineVersionStatus.DRAFT, recreated.status)
    }

    @Test
    fun `publishing a draft promotes it, archives the prior published version, and validates recognizers`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")
        val values = mapOf("contact" to "pat.example@clinic.example")

        val (pipeline, v1) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val created = pipelineWithStage(0.5)
            Pair(created, PipelineVersion.publish(created, Clock.fixed(t1, ZoneOffset.UTC)))
        }

        assertEquals(1, v1.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, v1.status)
        assertEquals(t1, v1.publishedAt)
        assertNull(v1.archivedAt)

        handle.transaction {
            val stage = PipelineStage.findByPipeline(pipeline.id).single()
            stage.scoreThreshold = 0.9
            PipelineStage.update(stage)
        }
        val draftV2 = handle.transaction { PipelineVersion.createDraft(pipeline) }
        assertEquals(2, draftV2.number)
        assertEquals(PipelineVersionStatus.DRAFT, draftV2.status)
        assertEquals(v1.id, handle.transaction { PipelineVersion.findPublished(pipeline.id) }?.id)
        assertEquals(draftV2.id, handle.transaction { PipelineVersion.findDraft(pipeline.id) }?.id)
        assertEquals(draftV2.id, handle.transaction { PipelineVersion.latest(pipeline.id) }?.id)

        val publishedV2 = handle.transaction { PipelineVersion.publish(draftV2, Clock.fixed(t2, ZoneOffset.UTC)) }
        val reloadedV1 = handle.transaction { PipelineVersion.findById(v1.id) }
            ?: error("Version 1 is missing")

        assertEquals(draftV2.id, publishedV2.id)
        assertEquals(2, publishedV2.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, publishedV2.status)
        assertEquals(t2, publishedV2.publishedAt)
        assertNull(publishedV2.archivedAt)

        assertEquals(PipelineVersionStatus.ARCHIVED, reloadedV1.status)
        assertEquals(t1, reloadedV1.publishedAt)
        assertEquals(t2, reloadedV1.archivedAt)

        assertEquals(publishedV2.id, handle.transaction { PipelineVersion.findPublished(pipeline.id) }?.id)
        assertNull(handle.transaction { PipelineVersion.findDraft(pipeline.id) })
        assertEquals(
            listOf(publishedV2.id, reloadedV1.id),
            handle.transaction { PipelineVersion.findByPipeline(pipeline.id).map { it.id } },
        )

        assertEquals(setOf("contact"), PipelineClassifier(reloadedV1).classify(values).paths)
        assertEquals(emptySet<String>(), PipelineClassifier(publishedV2).classify(values).paths)
        assertEquals(reloadedV1.id, handle.transaction { PipelineVersion.findByDigest(reloadedV1.digest) }?.id)
        assertEquals(publishedV2.id, handle.transaction { PipelineVersion.findByDigest(publishedV2.digest) }?.id)

        val brokenRecognizer = Recognizer(
            name = "Broken",
            kind = RecognizerKind.PATTERN,
            patterns = listOf(ScoredPattern("Bad", "[unclosed", 0.9)),
        )
        val badDefinition = PipelineDefinition(
            pipelineId = pipeline.id,
            name = pipeline.name,
            contextWindow = 5,
            contextBoost = 0.35,
            contextFloor = 0.4,
            stages = listOf(
                StageDefinition(
                    name = "BadStage",
                    scoreThreshold = 0.5,
                    dataTypes = listOf(
                        StageDataType(UUID.randomUUID(), "BROKEN", emptyList(), listOf(brokenRecognizer)),
                    ),
                ),
            ),
        )
        val badDraft = handle.transaction { PipelineVersion.createDraft(pipeline, badDefinition) }
        assertThrows(IllegalArgumentException::class.java) {
            handle.transaction { PipelineVersion.publish(badDraft) }
        }
        assertEquals(PipelineVersionStatus.DRAFT, handle.transaction { PipelineVersion.findById(badDraft.id) }?.status)
        assertEquals(publishedV2.id, handle.transaction { PipelineVersion.findPublished(pipeline.id) }?.id)
    }

    @Test
    fun `publish pipeline refreshes and promotes an existing draft and stays idempotent without a draft`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")
        val t3 = Instant.parse("2026-04-03T10:00:00Z")

        val (pipeline, v1) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val created = pipelineWithStage(0.5)
            Pair(created, PipelineVersion.publish(created, Clock.fixed(t1, ZoneOffset.UTC)))
        }

        val unchanged = handle.transaction { PipelineVersion.publish(pipeline, Clock.fixed(t2, ZoneOffset.UTC)) }
        assertEquals(v1.id, unchanged.id)
        assertEquals(t1, unchanged.publishedAt)
        assertEquals(PipelineVersionStatus.PUBLISHED, unchanged.status)

        val draftV2 = handle.transaction { PipelineVersion.createDraft(pipeline) }
        handle.transaction {
            val stage = PipelineStage.findByPipeline(pipeline.id).single()
            stage.scoreThreshold = 0.75
            PipelineStage.update(stage)
        }

        val promoted = handle.transaction { PipelineVersion.publish(pipeline, Clock.fixed(t3, ZoneOffset.UTC)) }
        val archivedV1 = handle.transaction { PipelineVersion.findById(v1.id) }
            ?: error("Version 1 is missing")

        assertEquals(draftV2.id, promoted.id)
        assertEquals(2, promoted.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, promoted.status)
        assertEquals(t3, promoted.publishedAt)
        assertNull(promoted.archivedAt)
        assertEquals(0.75, promoted.read().stages.single().scoreThreshold)
        assertEquals(PipelineVersionStatus.ARCHIVED, archivedV1.status)
        assertEquals(t3, archivedV1.archivedAt)
        assertNull(handle.transaction { PipelineVersion.findDraft(pipeline.id) })
    }

    @Test
    fun `archiving a published version keeps it runnable and publishing again creates a new version`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")
        val t3 = Instant.parse("2026-04-03T10:00:00Z")
        val values = mapOf("contact" to "pat.example@clinic.example")

        val (pipeline, v1) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val created = pipelineWithStage(0.5)
            Pair(created, PipelineVersion.publish(created, Clock.fixed(t1, ZoneOffset.UTC)))
        }

        val archivedV1 = handle.transaction { PipelineVersion.archive(v1, Clock.fixed(t2, ZoneOffset.UTC)) }
        assertEquals(PipelineVersionStatus.ARCHIVED, archivedV1.status)
        assertEquals(t1, archivedV1.publishedAt)
        assertEquals(t2, archivedV1.archivedAt)
        assertNull(handle.transaction { PipelineVersion.findPublished(pipeline.id) })
        assertEquals(setOf("contact"), PipelineClassifier(archivedV1).classify(values).paths)
        assertEquals(archivedV1.id, handle.transaction { PipelineVersion.findByDigest(archivedV1.digest) }?.id)

        val v2 = handle.transaction { PipelineVersion.publish(pipeline, Clock.fixed(t3, ZoneOffset.UTC)) }
        assertEquals(2, v2.number)
        assertEquals(PipelineVersionStatus.PUBLISHED, v2.status)
        assertEquals(t3, v2.publishedAt)
        assertNull(v2.archivedAt)
        assertEquals(archivedV1.digest, v2.digest)

        val draftV3 = handle.transaction { PipelineVersion.createDraft(pipeline) }
        assertEquals(archivedV1.digest, draftV3.digest)
        assertEquals(archivedV1.id, handle.transaction { PipelineVersion.findByDigest(archivedV1.digest) }?.id)
    }

    @Test
    fun `immutability guards reject invalid transitions and edits on published or archived versions`() {
        val t1 = Instant.parse("2026-04-01T10:00:00Z")
        val t2 = Instant.parse("2026-04-02T10:00:00Z")

        val (pipeline, v1) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val created = pipelineWithStage(0.5)
            Pair(created, PipelineVersion.publish(created, Clock.fixed(t1, ZoneOffset.UTC)))
        }
        val draft = handle.transaction { PipelineVersion.createDraft(pipeline) }
        val definition = draft.read()

        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.archive(draft) } }

        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(v1, definition) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(v1, pipeline) }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.discardDraft(v1) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(v1) } }

        val publishedDraft = handle.transaction { PipelineVersion.publish(draft, Clock.fixed(t2, ZoneOffset.UTC)) }
        val archivedV1 = handle.transaction { PipelineVersion.findById(v1.id) }
            ?: error("Version 1 is missing")

        // Stale draft reference is now published, so draft operations must fail.
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(draft, definition) }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.discardDraft(draft) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(draft) } }

        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(archivedV1, definition) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.saveDraft(archivedV1, pipeline) }
        }
        assertThrows(IllegalStateException::class.java) {
            handle.transaction { PipelineVersion.discardDraft(archivedV1) }
        }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.publish(archivedV1) } }
        assertThrows(IllegalStateException::class.java) { handle.transaction { PipelineVersion.archive(archivedV1) } }

        assertEquals(PipelineVersionStatus.PUBLISHED, publishedDraft.status)
        assertEquals(PipelineVersionStatus.ARCHIVED, archivedV1.status)
    }

    @Test
    fun `database enforces single draft, single published, and status timestamp constraints`() {
        val now = Instant.parse("2026-04-01T10:00:00Z")
        val (pipelineA, pipelineB, sample) = handle.transaction {
            DataTypeTemplate.install(DataTypeTemplate.entries, admin)
            val a = pipelineWithStage(0.5)
            val b = ClassificationPipeline.create(ClassificationPipeline("Second", null))
            PipelineStage.define(PipelineStage(b.id, 1, "Identifiers", 0.5))
            val published = PipelineVersion.publish(a, Clock.fixed(now, ZoneOffset.UTC))
            Triple(a, b, published)
        }

        val draftA = handle.transaction { PipelineVersion.createDraft(pipelineA) }
        val draftB = handle.transaction { PipelineVersion.createDraft(pipelineB) }
        assertEquals(PipelineVersionStatus.DRAFT, draftA.status)
        assertEquals(PipelineVersionStatus.DRAFT, draftB.status)

        // Direct inserts bypass Kotlin guards so PostgreSQL indexes and check constraints are exercised directly.
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(pipelineA.id, 99, PipelineVersionStatus.DRAFT, sample.digest, sample.definition),
                )
            }
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineA.id,
                        98,
                        PipelineVersionStatus.PUBLISHED,
                        sample.digest,
                        sample.definition,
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
                    sample.digest,
                    sample.definition,
                    publishedAt = now,
                    archivedAt = now,
                ),
            )
            PipelineVersion.create(
                PipelineVersion(
                    pipelineA.id,
                    91,
                    PipelineVersionStatus.ARCHIVED,
                    sample.digest,
                    sample.definition,
                    publishedAt = now,
                    archivedAt = now,
                ),
            )
        }

        // Status/timestamp check constraints on a fresh pipeline with no draft or published rows.
        val pipelineC = handle.transaction {
            ClassificationPipeline.create(ClassificationPipeline("Third", null))
        }
        assertThrows(Exception::class.java) {
            handle.transaction {
                PipelineVersion.create(
                    PipelineVersion(
                        pipelineC.id,
                        10,
                        PipelineVersionStatus.DRAFT,
                        sample.digest,
                        sample.definition,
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
                        11,
                        PipelineVersionStatus.DRAFT,
                        sample.digest,
                        sample.definition,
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
                        12,
                        PipelineVersionStatus.PUBLISHED,
                        sample.digest,
                        sample.definition,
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
                        13,
                        PipelineVersionStatus.PUBLISHED,
                        sample.digest,
                        sample.definition,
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
                        14,
                        PipelineVersionStatus.ARCHIVED,
                        sample.digest,
                        sample.definition,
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
                        15,
                        PipelineVersionStatus.ARCHIVED,
                        sample.digest,
                        sample.definition,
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
}
