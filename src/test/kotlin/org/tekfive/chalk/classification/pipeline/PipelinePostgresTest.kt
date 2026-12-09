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
import org.tekfive.chalk.classification.DataType
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.NormalizationRule
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.model.ModelWorkerFiles
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.tekfive.keep.db.DatabaseHandle
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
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
}
