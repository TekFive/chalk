package org.tekfive.chalk.scenarios

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.prf.PredefinedPrfParameters
import com.google.crypto.tink.prf.PrfConfig
import com.google.crypto.tink.prf.PrfSet
import org.tekfive.chalk.anonymization.AnonymizationKey
import org.tekfive.chalk.anonymization.AnonymizationMapping
import org.tekfive.chalk.anonymization.AnonymizationMethod
import org.tekfive.chalk.anonymization.AnonymizationProfile
import org.tekfive.chalk.anonymization.AnonymizationRecorder
import org.tekfive.chalk.anonymization.AnonymizationSummary
import org.tekfive.chalk.anonymization.Anonymizer
import org.tekfive.chalk.anonymization.RestoreSummary
import org.tekfive.chalk.anonymization.SyntheticValueSource
import org.tekfive.chalk.anonymization.ColumnAction
import org.tekfive.chalk.anonymization.Treatment
import org.tekfive.chalk.anonymization.ValueType
import org.tekfive.chalk.audit.AuditEntry
import org.tekfive.chalk.audit.event.AnonymizationEvents
import org.tekfive.chalk.classification.ClassificationSource
import org.tekfive.chalk.classification.ClassifiedData
import org.tekfive.chalk.classification.DataCategory
import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.chalk.classification.FieldClassification
import org.tekfive.chalk.classification.model.ClassificationModel
import org.tekfive.chalk.classification.pipeline.ContentPart
import org.tekfive.chalk.classification.pipeline.PipelineClassifier
import org.tekfive.chalk.classification.pipeline.TableColumn
import org.tekfive.chalk.classification.pipeline.TableContent
import org.tekfive.chalk.classification.recognizer.ContentKind
import org.tekfive.chalk.classification.recognizer.ValidationOutcome
import org.tekfive.chalk.classification.recognizer.Validator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.tekfive.keep.encryption.KeysetTemplate
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Content an application hides sensitive data in before it sends the content on. */
class AnonymizationScenarios : Scenario() {
    @Test
    fun `a record's fields are hidden whole and the same data inside a note is replaced where it stands`() {
        val intake = pipeline("Intake", recognizers(*IN_A_RECORD))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                id(DataTypeTemplate.US_SSN) to Treatment(AnonymizationMethod.Remove, AnonymizationMethod.Redact()),
                id(DataTypeTemplate.CREDIT_CARD) to Treatment(AnonymizationMethod.Mask(keepLast = 4)),
                id(DataTypeTemplate.PHONE_NUMBER) to Treatment(AnonymizationMethod.Redact("[phone]")),
                id(DataTypeTemplate.MEDICAL_RECORD_NUMBER) to Treatment(AnonymizationMethod.Redact()),
            ),
        )
        val record = mapOf(
            "patient.ssn" to "536-90-4399",
            "payment.card_number" to "4111 1111 1111 1111",
            "patient.email" to "m.okafor@example.test",
            "visit.note" to "Called 206-555-0142 about SSN 536-90-4399 (MRN: 00482913). " +
                "Card 4111-1111-1111-1111 is on file.",
        )

        val anonymized = anonymizer(intake, profile).anonymize(record)

        assertEquals(
            mapOf(
                "payment.card_number" to "**** **** **** 1111",
                "patient.email" to "m.okafor@example.test",
                "visit.note" to "Called [phone] about SSN [US SSN] (MRN: [Medical Record Number]). " +
                    "Card ****-****-****-1111 is on file.",
            ),
            anonymized.values(),
        )
        assertEquals(listOf(true, false, false, false), anonymized.parts.map { it.isRemoved })
    }

    @Test
    fun `a value that appears more often than a classification reports places for is replaced every time`() {
        val notes = pipeline("Notes", recognizers(DataTypeTemplate.US_SSN))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact("[hidden]")))
        val log = "Looked up SSN 536-90-4399 again. ".repeat(150)

        val part = anonymizer(notes, profile).anonymize(mapOf("audit.log" to log)).parts.single()

        assertEquals("Looked up SSN [hidden] again. ".repeat(150), part.text)
        assertEquals(150, part.replacements.size)
    }

    @Test
    fun `a paged document comes back with the page and position of every replacement and none of the text`() {
        val documents = pipeline("Documents", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))
        val pages = listOf(
            ContentPart("report.body", "Intake summary for the March review.", ContentKind.DOCUMENT_BODY, page = 1),
            ContentPart(
                "report.body",
                "The claimant's number is 536-90-4399, given by phone.",
                ContentKind.DOCUMENT_BODY,
                page = 2,
            ),
            ContentPart("report.footer", "   ", ContentKind.DOCUMENT_FOOTER, page = 2),
            ContentPart(
                "report.body",
                "Questions go to claims.desk@example.test.",
                ContentKind.DOCUMENT_BODY,
                page = 3,
            ),
        )

        val anonymizer = anonymizer(documents, profile)
        val parts = pages.flatMap { anonymizer.anonymize(listOf(it)).parts }

        assertEquals(
            listOf(
                "Intake summary for the March review.",
                "The claimant's number is [US SSN], given by phone.",
                "   ",
                "Questions go to [Email Address].",
            ),
            parts.map { it.text },
        )
        val places = mutableListOf<List<Any?>>()
        for (part in parts) {
            for (one in part.replacements) {
                places += listOf(part.page, one.start, one.end, one.newStart, one.newEnd, one.isWholeValue)
            }
        }
        assertEquals(listOf(listOf(2, 25, 36, 25, 33, false), listOf(3, 16, 40, 16, 31, false)), places)
        assertEquals(
            listOf(setOf(id(DataTypeTemplate.US_SSN)), setOf(id(DataTypeTemplate.EMAIL_ADDRESS))),
            parts.flatMap { it.replacements }.map { it.dataTypeIds },
        )
    }

    @Test
    fun `a data type the application states for a field hides the value even when nothing in it is recognized`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.PHONE_NUMBER))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byCategory = mapOf(DataCategory.DIRECT_IDENTITY to Treatment(AnonymizationMethod.Redact())),
        )
        val stated = ClassificationSource.Manual("synthetic-admin", start)
        val declared = ClassifiedData(listOf(FieldClassification("legacy.ref", id(DataTypeTemplate.US_SSN), stated)))
        val record = mapOf("legacy.ref" to "withheld-17", "legacy.note" to "withheld-17 was called on 206-555-0142")

        val anonymized = anonymizer(intake, profile).anonymize(record, declared)

        assertEquals(
            mapOf("legacy.ref" to "[US SSN]", "legacy.note" to "withheld-17 was called on [Phone Number]"),
            anonymized.values(),
        )
    }

    @Test
    fun `two data types found in the same stretch are replaced once, by the stricter method`() {
        val mail = pipeline("Mail", recognizers(DataTypeTemplate.EMAIL_ADDRESS, DataTypeTemplate.URL))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                id(DataTypeTemplate.EMAIL_ADDRESS) to Treatment(AnonymizationMethod.Redact()),
                id(DataTypeTemplate.URL) to Treatment(AnonymizationMethod.Mask(keepLast = 0)),
            ),
        )
        val note = mapOf(
            "visit.note" to "Reset at https://portal.example.com/reset?user=m.okafor@example.com or see " +
                "https://portal.example.com/help today.",
        )

        val part = anonymizer(mail, profile).anonymize(note).parts.single()

        assertEquals("Reset at [Email Address] or see *****://******.*******.***/**** today.", part.text)
        assertEquals(
            listOf(
                setOf(id(DataTypeTemplate.URL), id(DataTypeTemplate.EMAIL_ADDRESS)),
                setOf(id(DataTypeTemplate.URL)),
            ),
            part.replacements.map { it.dataTypeIds },
        )
    }

    @Test
    fun `a table is decided once for each column and the decision is applied to rows the plan never saw`() {
        val intake = pipeline("Intake", recognizers(*IN_A_RECORD))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Keep),
            byDataType = mapOf(
                id(DataTypeTemplate.US_SSN) to Treatment(AnonymizationMethod.Remove, AnonymizationMethod.Redact()),
                id(DataTypeTemplate.PHONE_NUMBER) to Treatment(AnonymizationMethod.Redact("[phone]")),
                id(DataTypeTemplate.CREDIT_CARD) to Treatment(AnonymizationMethod.Mask(keepLast = 4)),
            ),
        )
        val firstRows = TableContent(
            "Patients",
            listOf(
                TableColumn("ssn", listOf("536-90-4399", "536-81-2204", "on file")),
                TableColumn("contact", listOf("206-555-0142", "425-555-0187", "206-555-0199")),
                TableColumn("card_number", listOf("4111 1111 1111 1111", "5500 0000 0000 0004", null)),
                TableColumn("city", listOf("Springfield", "Riverton", "Lakewood")),
                TableColumn("notes", listOf("Prefers mornings.", "Call 206-555-0142 first.", "No notes.")),
                TableColumn("visits", listOf("3", "12", "7")),
            ),
        )
        val laterRows = TableContent(
            "Patients",
            listOf(
                TableColumn("ssn", listOf("536-77-1180")),
                TableColumn("contact", listOf("ask at the desk")),
                TableColumn("card_number", listOf("4111-1111-1111-1111")),
                TableColumn("city", listOf("Springfield")),
                TableColumn("notes", listOf("SSN 536-77-1180 was read back on 425-555-0187.")),
                TableColumn("visits", listOf("1")),
            ),
        )

        val anonymizer = anonymizer(intake, profile)
        val plan = anonymizer.plan(firstRows, types = mapOf("visits" to ValueType.NUMBER), trusted = setOf("visits"))
        val anonymized = anonymizer.anonymize(plan, laterRows)

        assertEquals(
            mapOf(
                "ssn" to ColumnAction.REPLACE_EVERY_CELL,
                "contact" to ColumnAction.REPLACE_EVERY_CELL,
                "card_number" to ColumnAction.EXAMINE_EVERY_CELL,
                "city" to ColumnAction.EXAMINE_EVERY_CELL,
                "notes" to ColumnAction.EXAMINE_EVERY_CELL,
                "visits" to ColumnAction.PASS_THROUGH,
            ),
            plan.columns.associate { it.name to it.action },
        )
        assertEquals(
            mapOf(
                "contact" to listOf("[phone]"),
                "card_number" to listOf("****-****-****-1111"),
                "city" to listOf("Springfield"),
                "notes" to listOf("SSN [US SSN] was read back on [phone]."),
                "visits" to listOf("1"),
            ),
            anonymized.table.columns.associate { it.name to it.cells },
        )
        assertEquals(listOf("ssn"), anonymized.removedColumns)
        assertEquals(3, anonymized.replacedCells)
    }

    @Test
    fun `a value that must stay a number is removed when its method would leave a placeholder`() {
        val intake = pipeline("Intake", recognizers(DataTypeTemplate.US_SSN))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Redact()))
        val record = mapOf("member.ssn" to "536904399", "member.plan" to "Gold")
        val table = TableContent("Members", listOf(TableColumn("ssn", listOf("536904399", "536812204"))))
        val anonymizer = anonymizer(intake, profile)

        val anonymized = anonymizer.anonymize(record, types = mapOf("member.ssn" to ValueType.NUMBER))
        val refused = assertThrows(IllegalArgumentException::class.java) {
            anonymizer.plan(table, types = mapOf("ssn" to ValueType.NUMBER))
        }

        assertEquals(mapOf("member.plan" to "Gold"), anonymized.values())
        assertEquals(
            "Column 'ssn' must stay NUMBER, which the method chosen for it would not leave. Name a method that " +
                "does, or remove the column.",
            refused.message,
        )
    }

    @Test
    fun `a message goes out under pseudonyms and the answer comes back with the originals restored`() {
        val notes = pipeline("Notes", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Pseudonym()))
        val recorder = Recorded()
        val anonymizer = db.transaction { Anonymizer.load(notes, profile, newKey(), recorder = recorder) }
        val mapping = AnonymizationMapping(recorder)

        val first = anonymizer.anonymize(
            mapOf("message" to "Reach m.okafor@example.test about SSN 536-90-4399."),
            mapping = mapping,
        )
        val second = anonymizer.anonymize(
            mapOf("message" to "M.Okafor@Example.test wrote again, and so did p.raman@example.test."),
            mapping = mapping,
        )

        val sent = first.values().getValue("message")
        val shape = Regex("Reach (Email-Address-[0-9A-F]{8}) about SSN (US-SSN-[0-9A-F]{8})\\.").matchEntire(sent)
        val (email, ssn) = requireNotNull(shape) { "The message did not go out under pseudonyms." }.destructured
        assertEquals(
            "$email wrote again, and so did Email-Address-",
            second.values().getValue("message").dropLast(9),
        )
        assertEquals(listOf(3, 0), listOf(mapping.size, mapping.shared))

        val reply = "I will write to ${email.lowercase()} and file it under $ssn's record."
        val stored = mapping.seal(aead, "conversation-1".toByteArray())
        val later = AnonymizationMapping.open(stored, aead, "conversation-1".toByteArray(), recorder)

        val restored = "I will write to m.okafor@example.test and file it under 536-90-4399's record."
        assertEquals(listOf(restored, restored), listOf(mapping.restore(reply), later.restore(reply)))
        assertEquals(
            listOf(
                mapOf(id(DataTypeTemplate.EMAIL_ADDRESS) to 1, id(DataTypeTemplate.US_SSN) to 1),
                mapOf(id(DataTypeTemplate.EMAIL_ADDRESS) to 2),
            ),
            recorder.anonymized.map { it.replacementsByDataType },
        )
        assertEquals(
            listOf(mapOf(id(DataTypeTemplate.EMAIL_ADDRESS) to 1, id(DataTypeTemplate.US_SSN) to 1)),
            recorder.restored.map { it.restoredByDataType }.distinct(),
        )
    }

    @Test
    fun `the dates of one person move by the same number of days, in the form each was written`() {
        val visits = pipeline("Visits", recognizers(DataTypeTemplate.DATE_TIME))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30)))
        val anonymizer = db.transaction { Anonymizer.load(visits, profile, newKey()) }
        val visit = mapOf(
            "visit.admitted" to "2027-03-12",
            "visit.discharged" to "03/19/2027",
            "visit.note" to "Admitted on 2027-03-12 and reviewed the same day.",
        )

        val moved = anonymizer.anonymize(visit, scope = "patient-1").values()
        val again = anonymizer.anonymize(visit, scope = "patient-1").values()

        val admitted = LocalDate.parse(moved.getValue("visit.admitted"))
        val discharged = LocalDate.parse(moved.getValue("visit.discharged"), DateTimeFormatter.ofPattern("MM/dd/uuuu"))
        val days = ChronoUnit.DAYS.between(LocalDate.parse("2027-03-12"), admitted)
        assertEquals(7L, ChronoUnit.DAYS.between(admitted, discharged))
        assertEquals(true, days != 0L && days in -30L..30L)
        assertEquals("Admitted on $admitted and reviewed the same day.", moved.getValue("visit.note"))
        assertEquals(moved, again)
    }

    @Test
    fun `a table's dates move together for each person the scope column names`() {
        val visits = pipeline("Visits", recognizers(DataTypeTemplate.DATE_TIME))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30)))
        val anonymizer = db.transaction { Anonymizer.load(visits, profile, newKey()) }
        val table = TableContent(
            "Visits",
            listOf(
                TableColumn("patient", listOf("patient-1", "patient-2", "patient-1", "patient-2")),
                TableColumn("visit_date", listOf("2027-03-12", "2027-03-12", "2027-03-19", "2027-04-02")),
            ),
        )

        val plan = anonymizer.plan(table, trusted = setOf("patient"), scopeColumn = "patient")
        val dates = anonymizer.anonymize(plan, table).table.columns.single { it.name == "visit_date" }.cells
            .map { LocalDate.parse(it) }

        assertEquals(ColumnAction.REPLACE_EVERY_CELL, plan.columns.single { it.name == "visit_date" }.action)
        assertEquals(listOf(7L, 21L), listOf(daysBetween(dates[0], dates[2]), daysBetween(dates[1], dates[3])))
        assertEquals(emptyList<LocalDate>(), dates.filter { it == LocalDate.parse("2027-03-12") })
    }

    @Test
    fun `a column's dates are read the way its unmistakable dates are written, unless the method says how`() {
        val visits = pipeline("Visit dates", recognizers(DataTypeTemplate.DATE_TIME))
        val table = TableContent(
            "Visits",
            listOf(
                TableColumn("european", listOf("13/01/2027", "03/04/2027", "25/12/2026")),
                TableColumn("american", listOf("01/13/2027", "04/03/2027", "12/25/2026")),
                TableColumn("unclear", listOf("03/04/2027", "05/06/2027", "07/08/2027")),
            ),
        )
        val stated = ClassificationSource.Manual("synthetic-admin", start)
        val dateTime = id(DataTypeTemplate.DATE_TIME)
        val declared = ClassifiedData(table.columns.map { FieldClassification("Visits.${it.name}", dateTime, stated) })
        val key = newKey()
        val byTheDates = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30)))
        val monthFirstStated = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Shift(maxDays = 30, isDayFirst = false)),
        )
        val anonymizer = db.transaction { Anonymizer.load(visits, byTheDates, key) }
        val told = db.transaction { Anonymizer.load(visits, monthFirstStated, key) }

        val plan = anonymizer.plan(table, declared)
        val moved = anonymizer.anonymize(plan, table).table.columns.associate { it.name to it.cells.map { it ?: "" } }
        val movedAsTold = told.anonymize(told.plan(table, declared), table).table.columns
            .single { it.name == "european" }.cells.map { it ?: "" }

        assertEquals(listOf(true, false, null), plan.columns.map { it.isDayFirst })
        val dayFirst = DateTimeFormatter.ofPattern("dd/MM/uuuu")
        val monthFirst = DateTimeFormatter.ofPattern("MM/dd/uuuu")
        val european = moved.getValue("european").map { LocalDate.parse(it, dayFirst) }
        val american = moved.getValue("american").map { LocalDate.parse(it, monthFirst) }
        val unclear = moved.getValue("unclear").map { LocalDate.parse(it, monthFirst) }
        // 13 January to 3 April is 80 days, and back to 25 December is 19. Read alone, 03/04 would be March 4.
        assertEquals(listOf(80L, -19L), european.drop(1).map { daysBetween(european[0], it) })
        assertEquals(european, american)
        // No date of the column says which way it is written, so 03/04, 05/06 and 07/08 are March, May and July.
        assertEquals(listOf(63L, 126L), unclear.drop(1).map { daysBetween(unclear[0], it) })
        // Told to read month first, 13/01 can still only be 13 January, and 03/04 is March 4, 50 days later.
        val january = LocalDate.parse(movedAsTold[0], dayFirst)
        assertEquals(50L, daysBetween(january, LocalDate.parse(movedAsTold[1], monthFirst)))
    }

    @Test
    fun `names come from the application's source, identifiers from ranges that belong to nobody, and all restore`() {
        val intake = pipeline("Intake", recognizers(*IN_A_RECORD, DataTypeTemplate.PERSON))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Synthetic))
        val madeUpNames = listOf("Alex Kim", "Dana Brooks", "Jordan Reyes", "Morgan Patel")
        val names = SyntheticValueSource { request ->
            if (request.template == DataTypeTemplate.PERSON) {
                madeUpNames[(request.seed % madeUpNames.size).toInt()]
            } else {
                null
            }
        }
        val anonymizer = db.transaction { Anonymizer.load(intake, profile, newKey(), names) }
        val mapping = AnonymizationMapping()
        val record = mapOf(
            "patient.name" to "Imani Okafor",
            "patient.ssn" to "536-90-4399",
            "patient.phone" to "(206) 555-0142",
            "patient.email" to "i.okafor@clinic.example.test",
        )

        val sent = anonymizer.anonymize(record, mapping = mapping).values()
        val again = anonymizer.anonymize(record).values()

        assertEquals(sent, again)
        assertEquals(
            listOf(true, true, true, true),
            listOf(
                sent.getValue("patient.name") in madeUpNames,
                Regex("9[0-9]{2}-[1-4][0-9]-[0-9]{4}").matches(sent.getValue("patient.ssn")),
                Regex("\\([2-9][0-9]{2}\\) 555-01[0-9]{2}").matches(sent.getValue("patient.phone")),
                Regex("user-[0-9a-f]{8}@example\\.com").matches(sent.getValue("patient.email")),
            ),
        )
        val reply = "Call ${sent.getValue("patient.name")} on ${sent.getValue("patient.phone")} about " +
            "${sent.getValue("patient.ssn")}, or write to ${sent.getValue("patient.email")}."
        assertEquals(
            "Call Imani Okafor on (206) 555-0142 about 536-90-4399, or write to i.okafor@clinic.example.test.",
            mapping.restore(reply),
        )
    }

    @Test
    fun `a made-up number with a check digit keeps its form, passes its checksum, and is from a range nobody uses`() {
        val templates = listOf(
            DataTypeTemplate.CREDIT_CARD,
            DataTypeTemplate.UK_NHS,
            DataTypeTemplate.US_NPI,
            DataTypeTemplate.ABA_ROUTING_NUMBER,
        )
        val billing = pipeline("Billing", recognizers(*templates.toTypedArray()))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Synthetic))
        val anonymizer = db.transaction { Anonymizer.load(billing, profile, newKey()) }
        val mapping = AnonymizationMapping()
        val record = mapOf(
            "payer.card" to "4111 1111 1111 1111",
            "payer.corporate_card" to "3782-822463-10005",
            "patient.nhs" to "943 476 5919",
            "provider.npi" to "1234567893",
            "payer.routing" to "123456780",
        )
        val stated = ClassificationSource.Manual("synthetic-admin", start)
        val declared = ClassifiedData(
            listOf(
                FieldClassification("payer.card", id(DataTypeTemplate.CREDIT_CARD), stated),
                FieldClassification("payer.corporate_card", id(DataTypeTemplate.CREDIT_CARD), stated),
                FieldClassification("patient.nhs", id(DataTypeTemplate.UK_NHS), stated),
                FieldClassification("provider.npi", id(DataTypeTemplate.US_NPI), stated),
                FieldClassification("payer.routing", id(DataTypeTemplate.ABA_ROUTING_NUMBER), stated),
            ),
        )

        val sent = anonymizer.anonymize(record, declared, mapping = mapping).values()

        val forms = mapOf(
            "payer.card" to "99[0-9]{2} [0-9]{4} [0-9]{4} [0-9]{4}",
            "payer.corporate_card" to "99[0-9]{2}-[0-9]{6}-[0-9]{5}",
            "patient.nhs" to "999 [0-9]{3} [0-9]{4}",
            "provider.npi" to "9[0-9]{9}",
            "payer.routing" to "(1[3-9]|20|3[3-9]|7[3-9]|8[1-9])[0-9]{7}",
        )
        val isInForm = forms.mapValues { Regex(it.value).matches(sent.getValue(it.key)) }
        assertEquals(record.keys.associateWith { true }, isInForm)
        val checksums = mapOf(
            "payer.card" to Validator.LUHN,
            "payer.corporate_card" to Validator.LUHN,
            "patient.nhs" to Validator.NHS_MOD11,
            "provider.npi" to Validator.NPI_LUHN,
        )
        val valid = ValidationOutcome.VALID
        assertEquals(checksums.mapValues { valid }, checksums.mapValues { it.value.validate(sent.getValue(it.key)) })
        // The routing check digit can rule a number out and proves none, so a number that passes is not ruled out.
        val routing = Validator.ABA_CHECKSUM.validate(sent.getValue("payer.routing"))
        assertEquals(ValidationOutcome.NOT_APPLICABLE, routing)
        assertEquals(sent, anonymizer.anonymize(record, declared).values())
        assertEquals(record, mapping.restore(sent))
    }

    @Test
    @NeedsModels
    fun `the people, place, and date a model finds in a note are replaced, and the people are restored`() {
        val notes = pipeline("Clinic notes", model(ClassificationModel.SPACY))
        val profile = AnonymizationProfile(
            everythingElse = Treatment(AnonymizationMethod.Redact()),
            byDataType = mapOf(id(DataTypeTemplate.PERSON) to Treatment(AnonymizationMethod.Pseudonym())),
        )
        val anonymizer = db.transaction { Anonymizer.load(notes, profile, newKey()) }
        val mapping = AnonymizationMapping()
        val note = "Priya Raman saw Imani Okafor in Tacoma on March 3, 2027. Imani Okafor will return for a chest film."

        val sent = anonymizer.anonymize(mapOf("visit.note" to note), mapping = mapping).values().getValue("visit.note")

        val form = Regex(
            "(Person-[0-9A-F]{8}) saw (Person-[0-9A-F]{8}) in \\[Location] on \\[Date/Time]\\. " +
                "(Person-[0-9A-F]{8}) will return for a chest film\\.",
        )
        val people = requireNotNull(form.matchEntire(sent)) { "The note did not come back in the expected form." }
        val (clinician, patient, patientAgain) = people.destructured
        assertEquals(listOf(true, false), listOf(patient == patientAgain, clinician == patient))
        assertEquals(
            "Priya Raman saw Imani Okafor in [Location] on [Date/Time]. Imani Okafor will return for a chest film.",
            mapping.restore(sent),
        )
    }

    @Test
    fun `with the ledger passed in, an anonymization and a restore are both in the history of who did them`() {
        val notes = pipeline("Notes", recognizers(DataTypeTemplate.US_SSN, DataTypeTemplate.EMAIL_ADDRESS))
        val profile = AnonymizationProfile(everythingElse = Treatment(AnonymizationMethod.Pseudonym()))
        val ledger = AnonymizationEvents(events, actor = { clinician }, context = { runType.ref("run-7") })
        val anonymizer = db.transaction { Anonymizer.load(notes, profile, newKey(), recorder = ledger) }
        val mapping = AnonymizationMapping(ledger)

        val sent = anonymizer.anonymize(
            mapOf("message" to "Reach m.okafor@example.test about SSN 536-90-4399."),
            mapping = mapping,
        )
        mapping.restore(sent.values().getValue("message"))
        mapping.restore("Nothing in this text was anonymized.")
        relay()

        val history = search.byActor(investigator, clinician).entries.map { it.entry }
        val ssn = "dataType.${id(DataTypeTemplate.US_SSN)}"
        val email = "dataType.${id(DataTypeTemplate.EMAIL_ADDRESS)}"
        assertEquals(listOf("anonymization.anonymized", "anonymization.restored"), history.map { it.action })
        assertEquals(
            listOf(
                mapOf("values" to "2", email to "1", ssn to "1", "parts" to "1", "gaps" to "0", "mapped" to "true"),
                mapOf("values" to "2", email to "1", ssn to "1"),
            ),
            history.map { attributesOf(it) },
        )
        assertEquals(listOf(runType.ref("run-7"), runType.ref("run-7")), history.map { it.context })
        assertEquals(true, chainVerifier.verify().isIntact)
    }

    private fun attributesOf(entry: AuditEntry): Map<String, String?> {
        val attributes = requireNotNull(entry.payload?.obj("attributes")) { "The entry has no attributes." }
        return attributes.keys.associateWith { attributes.string(it) }
    }

    private fun daysBetween(first: LocalDate, second: LocalDate): Long {
        return ChronoUnit.DAYS.between(first, second)
    }

    private val aead: Aead by lazy {
        KeysetTemplate.generateNewKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
    }

    private fun newKey(): AnonymizationKey {
        PrfConfig.register()
        val keys = KeysetHandle.generateNew(PredefinedPrfParameters.HMAC_SHA256_PRF)
        return AnonymizationKey(keys.getPrimitive(RegistryConfiguration.get(), PrfSet::class.java))
    }

    /** Keeps the summaries it is given, as an application's own history would. */
    private class Recorded : AnonymizationRecorder() {
        val anonymized = mutableListOf<AnonymizationSummary>()
        val restored = mutableListOf<RestoreSummary>()

        override fun anonymized(summary: AnonymizationSummary) {
            anonymized += summary
        }

        override fun restored(summary: RestoreSummary) {
            restored += summary
        }
    }

    private fun id(template: DataTypeTemplate): UUID {
        return dataType(template).id
    }

    private fun anonymizer(classifier: PipelineClassifier, profile: AnonymizationProfile): Anonymizer {
        return db.transaction { Anonymizer.load(classifier, profile) }
    }

    private companion object {
        val IN_A_RECORD = arrayOf(
            DataTypeTemplate.US_SSN,
            DataTypeTemplate.CREDIT_CARD,
            DataTypeTemplate.PHONE_NUMBER,
            DataTypeTemplate.EMAIL_ADDRESS,
            DataTypeTemplate.MEDICAL_RECORD_NUMBER,
        )
    }
}
